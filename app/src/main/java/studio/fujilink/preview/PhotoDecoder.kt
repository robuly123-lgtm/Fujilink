package studio.fujilink.preview

import android.content.ContentResolver
import android.graphics.*
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import androidx.core.graphics.scale
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import studio.fujilink.R
import studio.fujilink.core.*
import studio.fujilink.data.Photo
import studio.fujilink.data.localizedSourceCheck
import java.io.*
import java.util.Locale
import kotlin.math.*

internal class Segment(private val source: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        return source.read().also { if (it >= 0) remaining-- }
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0) return -1
        return source.read(b, off, min(remaining, len.toLong()).toInt()).also { if (it > 0) remaining -= it }
    }
    override fun skip(n: Long) = source.skip(min(n, remaining)).also { remaining -= it }
    override fun available() = min(remaining, source.available().toLong()).toInt()
}

internal fun <T> ContentResolver.withPreview(uri: Uri, name: String, block: (InputStream) -> T): T {
    val fd = openFileDescriptor(uri, "r") ?: throw FileNotFoundException()
    return ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
        if (extension(name) != "RAF") return@use block(stream)
        val header = ByteArray(96)
        DataInputStream(stream).readFully(header)
        val jpeg = rafPreview(header, stream.channel.size()) ?: throw IOException(tr(R.string.raf_preview_header_unreadable))
        stream.channel.position(jpeg.start)
        val first = stream.read()
        val second = stream.read()
        if (first != 0xff || second != 0xd8) throw IOException(tr(R.string.raf_no_embedded_jpeg))
        stream.channel.position(jpeg.start)
        block(Segment(stream, jpeg.length))
    }
}

internal fun ContentResolver.readExif(uri: Uri, name: String): ExifInterface? = runCatching {
    if (extension(name) == "RAF") withPreview(uri, name) { ExifInterface(it) }
    else openFileDescriptor(uri, "r")?.use { ExifInterface(it.fileDescriptor) }
}.getOrNull()

internal data class Frame(
    val bitmap: Bitmap, val width: Int, val height: Int,
    val rotation: Int, val flip: Boolean, val exif: ExifInterface?,
    val rawSize: Pair<Int, Int>? = null
) {
    val fujiNotes by lazy { readFujiNotes(exif?.getAttributeBytes(ExifInterface.TAG_MAKER_NOTE)) }
    val vertical get() = rotation == 90 || rotation == 270
    val displayWidth get() = if (vertical) height else width
    val displayHeight get() = if (vertical) width else height
    fun matrix(cx: Float, cy: Float, scale: Float) = Matrix().apply {
        setTranslate(-width / 2f, -height / 2f)
        if (flip) postScale(-1f, 1f)
        postRotate(rotation.toFloat())
        postScale(scale, scale)
        postTranslate(cx, cy)
    }
}

internal object PhotoDecoder {
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val permits = Semaphore(2)
    private fun options(w: Int, h: Int, pixels: Long): BitmapFactory.Options {
        if (w !in 1..100_000 || h !in 1..100_000) throw IOException(tr(R.string.preview_invalid_dimensions))
        var sample = 1
        while (w.toLong() * h / sample / sample > pixels) sample *= 2
        return BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
    }

    private fun decode(resolver: ContentResolver, photo: Photo, pixels: Long): Frame? {
        val uri = photo.uri.toUri()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.withPreview(uri, photo.original) { BitmapFactory.decodeStream(it, null, bounds) }
        val params = options(bounds.outWidth, bounds.outHeight, pixels)
        val bitmap = resolver.withPreview(uri, photo.original) { BitmapFactory.decodeStream(it, null, params) }
            ?: return null
        val exif = resolver.readExif(uri, photo.original)
        val raw = if (pixels > 200_000 && extension(photo.original) == "RAF") runCatching {
            val fd = resolver.openFileDescriptor(uri, "r") ?: return@runCatching null
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { stream ->
                val header = ByteArray(96)
                DataInputStream(stream).readFully(header)
                val jpeg = rafPreview(header, stream.channel.size()) ?: return@use null
                if (jpeg.cfaHeader < jpeg.start + jpeg.length || jpeg.cfaHeader >= photo.bytes) return@use null
                stream.channel.position(jpeg.cfaHeader)
                rafDimensions(stream)
            }
        }.getOrNull() else null
        return Frame(bitmap, bounds.outWidth, bounds.outHeight, exif?.rotationDegrees ?: 0,
            exif?.isFlipped ?: false, exif, raw)
    }

    suspend fun frame(resolver: ContentResolver, photo: Photo): Frame? = withContext(Dispatchers.IO) {
        permits.withPermit { safely { decode(resolver, photo, 3_200_000) } }
    }

    suspend fun thumb(resolver: ContentResolver, photo: Photo): Bitmap? = withContext(Dispatchers.IO) {
        cache.get(photo.sha256) ?: permits.withPermit {
            safely {
                val value = decode(resolver, photo, 180_000) ?: return@safely null
                val matrix = Matrix().apply {
                    if (value.flip) setScale(-1f, 1f)
                    postRotate(value.rotation.toFloat())
                }
                Bitmap.createBitmap(value.bitmap, 0, 0, value.bitmap.width, value.bitmap.height, matrix, true)
                    .also { cache.put(photo.sha256, it) }
            }
        }
    }

    suspend fun remote(key: String, get: suspend () -> ByteArray?): Bitmap? {
        cache.get(key)?.let { return it }
        val bytes = get() ?: return null
        return withContext(Dispatchers.Default) {
            safely {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options(bounds.outWidth, bounds.outHeight, 160_000))
                    ?.also { cache.put(key, it) }
            }
        }
    }

    @Suppress("DEPRECATION")
    suspend fun tile(resolver: ContentResolver, photo: Photo, rect: Rect): Bitmap? = withContext(Dispatchers.IO) {
        permits.withPermit {
            safely {
                if (rect.isEmpty || rect.width().toLong() * rect.height() > 4_500_000L) return@safely null
                val uri = photo.uri.toUri()
                fun region(decoder: BitmapRegionDecoder?): Bitmap? {
                    decoder ?: return null
                    return try { decoder.decodeRegion(rect, BitmapFactory.Options()) } finally { decoder.recycle() }
                }
                if (extension(photo.original) == "RAF") {
                    resolver.withPreview(uri, photo.original) { stream ->
                        if (stream.available() > 24 * 1024 * 1024) null
                        else region(BitmapRegionDecoder.newInstance(stream, false))
                    }
                } else {
                    resolver.openFileDescriptor(uri, "r")?.use { region(BitmapRegionDecoder.newInstance(it.fileDescriptor, false)) }
                }
            }
        }
    }

    private inline fun <T> safely(decode: () -> T?): T? = try { decode() }
    catch (_: OutOfMemoryError) { cache.evictAll(); null }
    catch (_: Exception) { null }
}

internal data class ExposureInfo(val shutter: String?, val aperture: String?, val iso: String?, val film: String?)

internal fun exposureInfo(frame: Frame?): ExposureInfo {
    val e = frame?.exif
    fun attr(tag: String) = e?.getAttribute(tag)?.trim()?.takeIf { it.isNotBlank() }
    fun number(tag: String) = e?.getAttributeDouble(tag, Double.NaN)?.takeIf { it.isFinite() }
    fun metric(value: Double) = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
    val shutter = number(ExifInterface.TAG_EXPOSURE_TIME)?.takeIf { it > 0 }?.let {
        if (it < 0.4) "1/${(1 / it).roundToInt()} s" else "${metric(it)} s"
    }
    val aperture = number(ExifInterface.TAG_F_NUMBER)?.takeIf { it > 0 }?.let { "ƒ/${metric(it)}" }
    val iso = (attr(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY) ?: attr("ISOSpeedRatings"))
        ?.takeIf { (it.toIntOrNull() ?: 0) > 0 }
    return ExposureInfo(shutter, aperture, iso, frame?.fujiNotes?.film)
}

internal fun metadata(frame: Frame?, photo: Photo): List<Pair<String, String>> {
    val e = frame?.exif
    fun attr(tag: String) = e?.getAttribute(tag)?.trim()?.takeIf { it.isNotBlank() }
    fun number(tag: String) = e?.getAttributeDouble(tag, Double.NaN)?.takeIf { it.isFinite() }
    fun metric(value: Double) = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
    val exposure = exposureInfo(frame)
    val wb = frame?.fujiNotes?.balance ?: when (attr(ExifInterface.TAG_WHITE_BALANCE)) {
        "0" -> tr(R.string.preview_wb_auto)
        "1" -> tr(R.string.preview_wb_manual)
        else -> null
    }
    val dimensions = if (frame == null) null else "${frame.width} × ${frame.height}"
    val embeddedLabel = tr(R.string.meta_embedded_preview_size)
    return listOf(
        tr(R.string.meta_camera) to attr(ExifInterface.TAG_MODEL),
        tr(R.string.meta_lens) to attr(ExifInterface.TAG_LENS_MODEL),
        tr(R.string.meta_shutter) to exposure.shutter,
        tr(R.string.meta_aperture) to exposure.aperture,
        "ISO" to exposure.iso,
        tr(R.string.meta_focal_length) to number(ExifInterface.TAG_FOCAL_LENGTH)?.let { "${metric(it)} mm" },
        tr(R.string.meta_exposure_compensation) to number(ExifInterface.TAG_EXPOSURE_BIAS_VALUE)?.let { "${metric(it)} EV" },
        tr(R.string.meta_white_balance) to wb,
        tr(R.string.meta_film_simulation) to exposure.film,
        tr(R.string.meta_captured) to (attr(ExifInterface.TAG_DATETIME_ORIGINAL) ?: displayDate(photo.takenAt)),
        tr(R.string.meta_resolution) to (if (extension(photo.original) == "RAF") frame?.rawSize?.let { "${it.first} × ${it.second}" }
            else dimensions),
        embeddedLabel to dimensions,
        tr(R.string.meta_file_size) to "%,d B".format(Locale.US, photo.bytes),
        tr(R.string.meta_save_location) to (photo.directory + photo.displayName),
        tr(R.string.meta_verification) to tr(R.string.photo_check_matches, localizedSourceCheck(photo.sourceCheck)),
        "SHA-256" to photo.sha256,
    ).filterNot { it.first == embeddedLabel && extension(photo.original) != "RAF" }
        .map { it.first to (it.second ?: "—") }
}

internal data class Analysis(val channels: Array<IntArray>, val mask: Bitmap?)

internal fun analyze(bitmap: Bitmap, highlights: Boolean, shadows: Boolean): Analysis {
    val ratio = min(1f, 700f / max(bitmap.width, bitmap.height))
    val w = max(1, (bitmap.width * ratio).roundToInt())
    val h = max(1, (bitmap.height * ratio).roundToInt())
    val scaled = bitmap.scale(w, h, true)
    val pixels = IntArray(w * h)
    scaled.getPixels(pixels, 0, w, 0, 0, w, h)
    val bins = Array(3) { IntArray(256) }
    for (i in pixels.indices) {
        val c = pixels[i]
        val r = c ushr 16 and 255
        val g = c ushr 8 and 255
        val b = c and 255
        bins[0][r]++; bins[1][g]++; bins[2][b]++
        pixels[i] = when {
            highlights && maxOf(r, g, b) >= 254 -> 0xbaff3650.toInt()
            shadows && maxOf(r, g, b) <= 3 -> 0xc04b77ff.toInt()
            else -> Color.TRANSPARENT
        }
    }
    return Analysis(bins, if (highlights || shadows) Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888) else null)
}
