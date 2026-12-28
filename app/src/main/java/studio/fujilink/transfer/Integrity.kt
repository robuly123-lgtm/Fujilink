package studio.fujilink.transfer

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
        if (length < 0 || length > expected - count) throw IntegrityError("收到的数据超过原文件大小")
        hash.update(data, offset, length)
        output?.write(data, offset, length)
        count += length
        progress(count)
    }

    fun complete(): Digest {
        if (expected <= 0 || count != expected) throw IntegrityError("文件大小不一致，未发布照片")
        return Digest(count, hash.digest().asHex())
    }

    /** Only for comparing the received prefix of an interrupted second pass. */
    fun interruptedPrefix(): Digest {
        check(count in 1 until expected)
        return Digest(count, hash.digest().asHex())
    }
}

internal fun hashFile(input: InputStream, size: Long, block: ByteArray = ByteArray(256 * 1024)): Digest {
    val stream = VerifiedStream(size)
    while (true) {
        val n = input.read(block)
        if (n < 0) break
        if (n == 0) throw IntegrityError("无法继续读取落盘文件")
        stream.accept(block, 0, n)
    }
    return stream.complete()
}

internal fun verify(stream: Digest, disk: Digest, source: Digest? = null) {
    if (stream != disk) throw IntegrityError("落盘 SHA-256 或长度不一致")
    if (source != null && stream != source) throw IntegrityError("源文件 SHA-256 或长度不一致")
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
