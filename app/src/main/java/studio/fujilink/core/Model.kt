package studio.fujilink.core

import androidx.annotation.StringRes
import studio.fujilink.R
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class Mode(@StringRes val titleRes: Int) { READER(R.string.mode_reader), TETHER(R.string.mode_tether) }

enum class Selection(@StringRes val titleRes: Int) {
    NEW(R.string.selection_new), UNSEEN(R.string.selection_unseen), MANUAL(R.string.selection_manual)
}

enum class MediaKind { JPEG, RAF, HEIF, OTHER }

enum class Filter(@StringRes val titleRes: Int) {
    ALL(R.string.filter_all), JPEG(R.string.filter_jpeg), RAF(R.string.filter_raf),
    PAIR(R.string.filter_pair), HEIF(R.string.filter_heif);

    fun accepts(kind: MediaKind): Boolean = when (this) {
        ALL -> true
        JPEG -> kind == MediaKind.JPEG
        RAF -> kind == MediaKind.RAF
        PAIR -> kind == MediaKind.JPEG || kind == MediaKind.RAF
        HEIF -> kind == MediaKind.HEIF
    }
}

data class Options(
    val mode: Mode = Mode.READER,
    val readerRule: Selection = Selection.UNSEEN,
    val tetherRule: Selection = Selection.NEW,
    val filter: Filter = Filter.ALL,
    val auto: Boolean = true,
    val useViewfinder: Boolean = true,
    val autoPreview: Boolean = true,
    val vibrate: Boolean = false,
    val readBackSource: Boolean = true,
    val folder: String = "Fujilink",
    val forcePtp: Boolean = false,
) {
    val rule get() = if (mode == Mode.READER) readerRule else tetherRule
    // A session choice must not overwrite the user's reader or live-view import preferences.
    fun forSession(photosOnly: Boolean, verifyCaptures: Boolean = false) = if (photosOnly || verifyCaptures)
        copy(mode = Mode.TETHER, tetherRule = Selection.NEW, auto = true, filter = Filter.ALL,
            useViewfinder = !photosOnly, autoPreview = photosOnly || autoPreview,
            readBackSource = verifyCaptures || readBackSource) else this
    fun withRule(value: Selection) = if (mode == Mode.READER) copy(readerRule = value) else copy(tetherRule = value)
    fun accepts(photo: RemotePhoto, isNew: Boolean): Boolean =
        auto && rule != Selection.MANUAL && (isNew || rule == Selection.UNSEEN) &&
            photo.kind()?.let { filter.accepts(it) } == true
}

private val rawTypes = mapOf(
    "DNG" to "image/x-adobe-dng", "ARW" to "image/x-sony-arw", "NEF" to "image/x-nikon-nef",
    "NRW" to "image/x-nikon-nrw", "CR2" to "image/x-canon-cr2", "CR3" to "image/x-canon-cr3",
    "ORF" to "image/x-olympus-orf", "RW2" to "image/x-panasonic-rw2", "PEF" to "image/x-pentax-pef",
    "SRW" to "image/x-samsung-srw", "TIF" to "image/tiff", "TIFF" to "image/tiff",
    "PNG" to "image/png", "WEBP" to "image/webp", "AVIF" to "image/avif", "JXL" to "image/jxl",
)

fun extension(name: String) = name.substringAfterLast('.', "").uppercase(Locale.ROOT)

fun mediaKind(name: String, code: Int = 0): MediaKind? {
    if (code == 0x3001 || !safeLeaf(name)) return null // PTP Association (folder)
    return when (val ext = extension(name)) {
        "JPG", "JPEG", "JPE" -> MediaKind.JPEG
        "RAF" -> MediaKind.RAF
        "HEIC", "HEIF", "HIF" -> MediaKind.HEIF
        in rawTypes -> MediaKind.OTHER
        else -> if (code in 0x3801..0x38ff && ext.matches(Regex("[A-Z0-9]{1,8}"))) MediaKind.OTHER else null
    }
}

fun originalMime(name: String): String = when (val ext = extension(name)) {
    "JPG", "JPEG", "JPE" -> "image/jpeg"
    "RAF" -> "image/x-fuji-raf"
    "HEIC" -> "image/heic"
    "HEIF", "HIF" -> "image/heif"
    else -> rawTypes[ext] ?: "image/x-${ext.lowercase(Locale.ROOT)}"
}

fun safeLeaf(value: String): Boolean =
    value.isNotBlank() && !value.startsWith('.') && !value.endsWith('.') && value.trim() == value &&
        value.none { it < ' ' || it in "\\/:*?\"<>|\u007f" || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' } &&
        value.toByteArray().size <= 240

fun validFolder(folder: String): Boolean =
    folder.toByteArray().size <= 150 && folder.split('/').let { it.size <= 5 && it.all(::safeLeaf) }

fun dateFolder(folder: String, timestamp: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    require(validFolder(folder))
    val date = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()
    return "Pictures/$folder/$date/"
}

fun todayStart(): Long = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
fun displayDate(millis: Long, pattern: String = "yyyy-MM-dd HH:mm:ss"): String =
    if (millis <= 0) "—" else Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern(pattern, Locale.CHINA))

fun Int.hex(min: Int = 4): String = "0x" + toUInt().toString(16).uppercase(Locale.ROOT).padStart(min, '0')
fun ByteArray.asHex(): String {
    val digits = "0123456789abcdef"
    return buildString(size * 2) {
        for (b in this@asHex) {
            append(digits[b.toInt() ushr 4 and 15])
            append(digits[b.toInt() and 15])
        }
    }
}
fun fingerprint(vararg fields: Any?): String = MessageDigest.getInstance("SHA-256")
    .digest(fields.joinToString("\u0000").toByteArray()).asHex()

data class RemotePhoto(
    val camera: String, // one-way device fingerprint; USB serial is never persisted in clear text
    val storage: Int,
    val handle: Int,
    val parent: Int,
    val name: String,
    val bytes: Long,
    val takenAt: Long,
    val modifiedAt: Long,
    val format: Int,
    val width: Int,
    val height: Int,
    val thumbBytes: Long,
) {
    fun kind() = mediaKind(name, format)
    fun key() = fingerprint(camera, storage, parent, handle, name, bytes, takenAt, modifiedAt, format, width, height)
    fun isReady() = bytes > 0 && bytes != 0xffff_ffffL && kind() != null
    fun sameObject(other: RemotePhoto?) = this === other || (other != null &&
        handle == other.handle && storage == other.storage && parent == other.parent && name == other.name &&
        camera == other.camera && bytes == other.bytes && format == other.format &&
        takenAt == other.takenAt && modifiedAt == other.modifiedAt && width == other.width && height == other.height)
    fun canIndex() = takenAt > 0 || modifiedAt > 0
    fun isGrowingFrom(earlier: RemotePhoto) = isReady() && camera == earlier.camera &&
        storage == earlier.storage && handle == earlier.handle && parent == earlier.parent &&
        name == earlier.name && format == earlier.format && takenAt == earlier.takenAt && bytes > earlier.bytes
    fun reconnectKey(): String? = if (!canIndex()) null
        else fingerprint(camera, storage, name, bytes, takenAt, modifiedAt, format, width, height)
}

data class Store(
    val id: Int, val name: String, val free: Long?, val capacity: Long?,
    val volatile: Boolean = false, val live: Boolean = false,
    // Positive StorageInfo evidence only. Never inferred from tether mode or a storage ID.
    val confirmedStillRam: Boolean = false,
)

data class CameraInfo(
    val identity: String,
    val model: String,
    val version: String,
    val protocol: String,
    val operations: Set<Int>,
    val events: Set<Int>,
    val stores: List<Store>,
    val battery: Int? = null,
    val usbMode: Int? = null,
    val mediaRecord: Int? = null,
    val priority: Int? = null,
    val bufferFree: Int? = null,
    val isFuji: Boolean = false,
    val releaseStills: Boolean = false,
    val releasedFiles: Int = 0,
) {
    fun readableStores() = stores.filterNot { it.live }
    fun looksTethered() = isFuji && (usbMode == 5 || stores.any { it.volatile || it.live })
}

enum class Phase { IDLE, PERMISSION, CONFIRM, OPENING, SCANNING, READY, RECONNECTING, CLOSING, ERROR }

data class LinkState(
    val phase: Phase = Phase.IDLE, val usbName: String? = null,
    val camera: CameraInfo? = null, val message: String = "",
    val scanned: Int = 0, val total: Int = 0,
    val sessionMode: Mode? = null, val liveSupported: Boolean = false,
    val reason: String? = null, val suggestedMode: Mode? = null, val transferIssue: String? = null,
    val monitorSession: Long? = null, val photosOnly: Boolean = false,
    val verifiedTransfer: Boolean = false,
    // A new prompt must discard earlier decisions even if Android reuses the same USB path.
    val xt5Confirmation: Int? = null,
) {
    val connected get() = phase == Phase.SCANNING || phase == Phase.READY
    val busy get() = phase == Phase.PERMISSION || phase == Phase.OPENING || phase == Phase.RECONNECTING ||
        phase == Phase.SCANNING || phase == Phase.CLOSING
}

enum class TransferStage(@StringRes val titleRes: Int) {
    PREPARING(R.string.stage_preparing), COPYING(R.string.stage_copying), DISK(R.string.stage_disk),
    SOURCE(R.string.stage_source), PUBLISHING(R.string.stage_publishing), RETRY(R.string.stage_retry)
}

data class Progress(
    val key: String, val name: String, val stage: TransferStage,
    val bytes: Long = 0, val total: Long = 0, val bytesPerSecond: Long? = null,
    val attempt: Int = 1,
) {
    private val measured get() = stage == TransferStage.COPYING || stage == TransferStage.SOURCE
    val ratio get() = if (measured && total > 0) (bytes.toDouble() / total).toFloat().coerceIn(0f, 1f) else null
    val secondsLeft get() = bytesPerSecond?.takeIf { it > 0 && total > bytes && measured }
        ?.let { (total - bytes + it - 1) / it }
}

open class LinkError(val detail: String, cause: Throwable? = null) : IOException(detail, cause)
class TransportLost(detail: String, cause: Throwable? = null) : LinkError(detail, cause)
class ModeError(detail: String, val suggestion: Mode? = null) : LinkError(detail)
class NoSpace : LinkError(tr(R.string.error_no_space))
class IntegrityError(detail: String) : LinkError(detail)

fun Throwable.publicReason(): String = when (this) {
    is LinkError -> detail
    is SecurityException -> tr(R.string.error_access_denied)
    is java.io.FileNotFoundException -> tr(R.string.error_local_missing)
    is IOException -> if (message?.contains("ENOSPC") == true) NoSpace().detail else tr(R.string.error_io)
    else -> tr(R.string.error_unexpected, javaClass.simpleName)
}
