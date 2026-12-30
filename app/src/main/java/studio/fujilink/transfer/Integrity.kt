package studio.fujilink.transfer

import studio.fujilink.R
import studio.fujilink.core.*
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

internal data class Digest(val size: Long, val sha256: String)

internal class VerifiedStream(
    private val expected: Long,
    private val output: OutputStream? = null,
    private val progress: (Long) -> Unit = {},
) {
    private val hash = MessageDigest.getInstance("SHA-256")
    var count: Long = 0
        private set

    fun accept(data: ByteArray, offset: Int, length: Int) {
        if (length < 0 || length > expected - count) throw IntegrityError(tr(R.string.integrity_data_exceeds))
        hash.update(data, offset, length)
        output?.write(data, offset, length)
        count += length
        progress(count)
    }

    fun complete(): Digest {
        if (expected <= 0 || count != expected) throw IntegrityError(tr(R.string.integrity_size_mismatch))
        return Digest(count, hash.digest().asHex())
    }

    /** Only for comparing the received prefix of an interrupted second pass. */
    fun interruptedPrefix(): Digest {
        check(count in 1 until expected)
        return Digest(count, hash.digest().asHex())
    }
}

internal fun hashFile(input: InputStream, size: Long, block: ByteArray = ByteArray(256 * 1024),
                      header: ByteArray? = null): Digest {
    val stream = VerifiedStream(size)
    while (true) {
        val n = input.read(block)
        if (n < 0) break
        if (n == 0) throw IntegrityError(tr(R.string.integrity_local_read_failed))
        if (header != null && stream.count < header.size) {
            val offset = stream.count.toInt()
            block.copyInto(header, offset, 0, minOf(n, header.size - offset))
        }
        stream.accept(block, 0, n)
    }
    return stream.complete()
}

// Additional positive identification for RAM release only. Never decode or rewrite the original.
internal fun matchesStillHeader(kind: MediaKind?, header: ByteArray): Boolean {
    if (header.size < 16) return false
    return when (kind) {
        MediaKind.JPEG -> header[0] == 0xff.toByte() && header[1] == 0xd8.toByte() && header[2] == 0xff.toByte()
        MediaKind.RAF -> String(header, 0, 15, Charsets.US_ASCII) == "FUJIFILMCCD-RAW"
        MediaKind.HEIF -> String(header, 4, 4, Charsets.US_ASCII) == "ftyp" &&
            String(header, 8, 4, Charsets.US_ASCII) in setOf("mif1", "msf1", "heic", "heix", "hevc", "hevx", "heim", "heis")
        else -> false
    }
}

internal fun verify(stream: Digest, disk: Digest, source: Digest? = null) {
    if (stream != disk) throw IntegrityError(tr(R.string.integrity_disk_mismatch))
    if (source != null && stream != source) throw IntegrityError(tr(R.string.integrity_source_mismatch))
}

/** Windowed clock: show a real rate only after bytes have actually crossed the wire. */
internal class Meter(private val start: Long) {
    private var last = start
    private var base = start
    private var baseBytes = 0L
    fun sample(time: Long, bytes: Long, total: Long): Long? {
        if (time - last < 160 && bytes != total) return null
        last = time
        val delta = time - base
        if (delta <= 0 || bytes <= baseBytes) return null
        val speed = (bytes - baseBytes) * 1000L / delta
        if (delta >= 1000) {
            base = time
            baseBytes = bytes
        }
        return speed
    }
}
