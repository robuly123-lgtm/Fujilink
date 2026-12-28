package studio.fujilink.transfer

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as Col
import androidx.exifinterface.media.ExifInterface
import androidx.core.net.toUri
import kotlinx.coroutines.*
import studio.fujilink.core.*
import studio.fujilink.data.*
import studio.fujilink.usb.CameraPort
import studio.fujilink.usb.PtpRefused
import studio.fujilink.preview.Segment
import studio.fujilink.preview.readExif
import java.io.IOException
import java.io.BufferedOutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class Saved(val photo: Photo, val fresh: Boolean)

internal class PhotoStore(
    private val resolver: ContentResolver, private val dao: LibraryDao,
    private val trace: (String) -> Unit
) {
    private val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val window = TransferWindow()
    private val diskBuffer by lazy { ByteArray(256 * 1024) }
    private data class LocalCheck(val digest: Digest, val diskMs: Long, val takenAt: Long)
    private data class Location(val name: String, val path: String, val pending: Boolean)

    private fun location(uri: Uri): Location? =
        (resolver.query(uri, arrayOf(Col.DISPLAY_NAME, Col.RELATIVE_PATH, Col.IS_PENDING), null, null, null)
            ?: throw LinkError("无法查询手机相册，请重试"))
            .use { c -> if (c.moveToFirst()) Location(c.getString(0), c.getString(1), c.getInt(2) == 1) else null }

    fun exists(photo: Photo): Boolean = runCatching {
        resolver.openFileDescriptor(photo.uri.toUri(), "r")?.use { it.statSize == photo.bytes } == true
    }.getOrDefault(false)

    @Synchronized private fun disk(uri: Uri, size: Long, prefixOnly: Boolean = false): Digest =
        resolver.openInputStream(uri)?.use {
            hashFile(if (prefixOnly) Segment(it, size) else it, size, diskBuffer)
        }
            ?: throw LinkError("无法重新读取相册原图")

    // A record is never removed from the camera. This guard applies only to our own
    // unpublished MediaStore allocations, including interrupted writes after process death.
    private fun discard(uri: Uri) {
        if (uri.authority == MediaStore.AUTHORITY && location(uri)?.pending == true) {
            resolver.delete(uri, "${Col.IS_PENDING} = ?", arrayOf("1"))
        }
    }

    private fun publish(uri: Uri) {
        val values = ContentValues().apply { put(Col.IS_PENDING, 0) }
        if (resolver.update(uri, values, null, null) != 1) throw LinkError("相册发布失败")
    }

    private suspend fun finishVerified(entry: PendingWrite, pending: Boolean, reread: Boolean): Photo {
        val photo = checkNotNull(entry.verified)
        val uri = entry.target.toUri()
        if (entry.target != photo.uri || uri.authority != MediaStore.AUTHORITY || photo.original != photo.displayName)
            throw IntegrityError("暂存记录与原图不符")
        if (reread) verify(Digest(photo.bytes, photo.sha256), disk(uri, photo.bytes))
        if (pending) publish(uri)
        val actual = location(uri)
        if (actual == null || actual.pending || actual.name != photo.original || actual.path != photo.directory)
            throw IntegrityError("手机相册已变更文件名或目录，请核对原图")
        dao.finish(entry.sourceKey, entry.camera, photo, true)
        return photo
    }

    suspend fun recover() {
        for (entry in dao.pending()) {
            val uri = entry.target.toUri()
            try {
                val target = location(uri)
                val verified = entry.verified
                if (target == null || verified == null) {
                    if (target?.pending == true) discard(uri)
                    dao.forgetWrite(entry.target)
                    continue
                }
                finishVerified(entry, target.pending, reread = true)
                trace("恢复已校验的本地文件")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                trace("保留中断记录：${e.publicReason()}")
            }
        }
    }

    private fun freeDirectory(name: String, path: String): String {
        val found = resolver.query(files, arrayOf(Col._ID), "${Col.RELATIVE_PATH}=? AND ${Col.DISPLAY_NAME}=?",
            arrayOf(path, name), null)?.use { it.moveToFirst() } ?: false
        return if (found) "${path}同名-${System.currentTimeMillis()}/" else path
    }

    private fun allocate(name: String, path: String, shot: Long): Uri {
        if (!safeLeaf(name)) throw LinkError("原文件名不受手机支持")
        // Allocate a fresh row; never resolve a pre-existing file for writing.
        // Providers may add a suffix on collision. Use a separate directory when possible.
        for (attempt in 0..2) {
            val folder = if (attempt == 0) freeDirectory(name, path) else "${path}同名-${System.currentTimeMillis()}-$attempt/"
            val values = ContentValues().apply {
                put(Col.DISPLAY_NAME, name)
                put(Col.MIME_TYPE, originalMime(name))
                put(Col.RELATIVE_PATH, folder)
                put(Col.IS_PENDING, 1)
                if (shot > 0) put(Col.DATE_TAKEN, shot)
            }
            val uri = try {
                resolver.insert(images, values)
            } catch (e: IllegalArgumentException) {
                throw LinkError("系统相册不支持此文件格式", e)
            } ?: throw LinkError("相册无法创建文件")
            try {
                val actual = location(uri) ?: throw LinkError("相册未返回暂存文件")
                if (!actual.pending) throw LinkError("相册无法隔离未完成的原图")
                if (actual.name == name) return uri
            } catch (e: Exception) {
                runCatching { discard(uri) }
                throw e
            }
            discard(uri)
        }
        throw LinkError("无法保留原始文件名")
    }

    private fun captureTime(uri: Uri, name: String): Long = runCatching {
        val raw = resolver.readExif(uri, name)?.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
        raw?.let { value ->
            LocalDateTime.parse(value.take(19), DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
    }.getOrNull() ?: 0L

    private fun ensureSpace(size: Long) {
        val free = StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
        if (free - 32L * 1024 * 1024 < size) throw NoSpace()
    }

    suspend fun save(
        camera: CameraPort, task: TransferTask, options: Options, attempt: Int,
        onProgress: (Progress) -> Unit
    ): Saved = coroutineScope {
        val p = task.remote
        val started = SystemClock.elapsedRealtime()
        if (!p.isReady()) throw LinkError("源文件尚未就绪")
        val context = currentCoroutineContext()
        val progress = Progress(task.key, p.name, TransferStage.COPYING, total = p.bytes, attempt = attempt)
        // A provider or Room failure after the durable journal must not cause
        // another USB download or a second publication of the same original.
        dao.verifiedWrite(task.key)?.let { write ->
            val target = location(write.target.toUri())
            if (target != null) {
                if (write.camera != p.camera || write.verified?.bytes != p.bytes || write.verified.original != p.name)
                    throw IntegrityError("待恢复原图与当前任务不符")
                onProgress(progress.copy(stage = TransferStage.DISK))
                val recovered = finishVerified(write, target.pending, reread = true)
                return@coroutineScope Saved(recovered, true)
            }
            dao.forgetWrite(write.target)
        }
        ensureSpace(p.bytes)
        val time = p.takenAt.takeIf { it > 0 } ?: p.modifiedAt
        val dir = dateFolder(options.folder, time.takeIf { it > 0 } ?: System.currentTimeMillis())
        val uri = allocate(p.name, dir, time)
        var journal = PendingWrite(uri.toString(), task.key, p.camera)
        var durable = false
        try {
            dao.journal(journal)
            onProgress(progress)
            val start = SystemClock.elapsedRealtime()
            val meter = Meter(start)
            val pfd = resolver.openFileDescriptor(uri, "w") ?: throw LinkError("无法写入手机相册")
            var elapsed: Long
            val fromCamera = ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
                // The window already coalesces large photos into 256 KiB writes.
                val buffered = if (p.bytes >= TransferWindow.MIN_BYTES) out
                    else BufferedOutputStream(out, minOf(p.bytes, 256L * 1024).toInt())
                val sink = VerifiedStream(p.bytes, buffered) { count ->
                    meter.sample(SystemClock.elapsedRealtime(), count, p.bytes)?.let { rate ->
                        onProgress(progress.copy(bytes = count, bytesPerSecond = rate))
                    }
                }
                window.copy(p.bytes, sink::accept) { camera.stream(p, it) }
                val digest = sink.complete()
                buffered.flush()
                elapsed = SystemClock.elapsedRealtime() - start
                out.fd.sync()
                digest
            }
            val volatile = camera.info.stores.any { it.id == p.storage && it.volatile }
            val synced = SystemClock.elapsedRealtime()
            val full = progress.copy(bytes = p.bytes, stage = TransferStage.DISK)
            // The shot may exist only in camera RAM. After a complete USB response and
            // fsync, finish the phone-side verification even if the cable is pulled.
            withContext(if (volatile) NonCancellable else kotlin.coroutines.EmptyCoroutineContext) {
                onProgress(full)
                // Reopen only after sync and close. The EXIF lookup can also finish
                // while the USB owner is still checking the camera's second copy.
                val phone = async(Dispatchers.IO) {
                    val begin = SystemClock.elapsedRealtime()
                    val digest = disk(uri, p.bytes)
                    val duration = SystemClock.elapsedRealtime() - begin
                    LocalCheck(digest, duration, captureTime(uri, p.name))
                }
                var sourceCheck = SOURCE_DISABLED
                var source: Digest? = null
                var prefix: Digest? = null
                var sourceMs = 0L
                if (options.readBackSource) {
                    val checking = progress.copy(stage = TransferStage.SOURCE)
                    onProgress(checking)
                    val readStart = SystemClock.elapsedRealtime()
                    val readMeter = Meter(readStart)
                    val independent = VerifiedStream(p.bytes) { count ->
                        readMeter.sample(SystemClock.elapsedRealtime(), count, p.bytes)?.let { rate ->
                            onProgress(checking.copy(bytes = count, bytesPerSecond = rate))
                        }
                    }
                    try {
                        val after = if (context.isActive) camera.inspect(p.handle) else null
                        if (volatile && !p.sameObject(after) && after?.isGrowingFrom(p) != true) {
                            sourceCheck = if (after == null) "临时源已不可用" else "临时对象已替换，未复读"
                        } else {
                            if (!p.sameObject(after)) throw IntegrityError("源对象已改变，等待重新读取")
                            window.copy(p.bytes, independent::accept) { camera.reread(p, it) }
                            source = independent.complete()
                            sourceCheck = SOURCE_VERIFIED
                        }
                    } catch (e: PtpRefused) {
                        if (!volatile || e.response !in setOf(0x2008, 0x200f, 0x2005, 0x2019)) throw e
                        sourceCheck = if (e.response == 0x2019) "相机忙，未完成复读" else "相机不允许复读"
                    } catch (e: TransportLost) {
                        if (!volatile) throw e
                        sourceCheck = "源已断开，未完成复读"
                    }
                    // A disconnect can lose just the final PTP response. Never
                    // ignore contradictory bytes that already reached the phone.
                    if (source == null && independent.count > 0L) {
                        if (independent.count == p.bytes) source = independent.complete()
                        else prefix = independent.interruptedPrefix()
                    }
                    sourceMs = SystemClock.elapsedRealtime() - readStart
                    if (!phone.isCompleted) onProgress(full)
                }
                val local = phone.await()
                verify(fromCamera, local.digest, source)
                // A missing final USB response cannot turn contradictory bytes into
                // success, even when only a prefix of the volatile object survived.
                if (prefix != null && prefix != disk(uri, prefix.size, prefixOnly = true))
                    throw IntegrityError("源文件复读中断，已收部分与落盘原图不一致")
                fun logVerified() {
                    trace("SHA-256 · 传输与落盘一致 · $sourceCheck")
                    trace("原图 ${p.bytes} B · 首遍 $elapsed ms · 同步 ${synced - start - elapsed} ms · " +
                        "落盘复读 ${local.diskMs} ms · 源复读 $sourceMs ms · 总计 ${SystemClock.elapsedRealtime() - started} ms")
                }
                val old = dao.byHash(fromCamera.sha256)
                if (old != null && exists(old) && disk(old.uri.toUri(), old.bytes) == fromCamera) {
                    dao.finish(task.key, p.camera, old, false)
                    logVerified()
                    return@withContext Saved(old, false)
                }
                onProgress(full.copy(stage = TransferStage.PUBLISHING))
                val taken = local.takenAt.takeIf { it > 0 } ?: time
                val place = finalizeName(uri, p.name, options.folder, dir, time, taken)
                val photo = Photo(fromCamera.sha256, uri.toString(), p.name, place.name, place.path, p.bytes,
                    taken, System.currentTimeMillis(), elapsed, sourceCheck)
                journal = journal.copy(verified = photo)
                withContext(NonCancellable) {
                    dao.journal(journal)
                    durable = true
                    finishVerified(journal, pending = true, reread = false)
                }
                logVerified()
                Saved(photo, true)
            }
        } catch (e: IntegrityError) {
            camera.disableReadAhead()
            throw e
        } catch (e: IOException) {
            if (e.message?.contains("ENOSPC") == true) throw NoSpace()
            throw e
        } finally {
            if (!durable) withContext(NonCancellable) {
                runCatching { discard(uri); dao.forgetWrite(uri.toString()) }
                    .onFailure { trace("暂存项将在下次启动时清理") }
            }
        }
    }

    private fun finalizeName(uri: Uri, name: String, folder: String, dir: String, time: Long, taken: Long): Location {
        if (taken > 0) {
            val actualDay = dateFolder(folder, taken)
            if (dir != actualDay || time != taken) {
                val values = ContentValues().apply {
                    put(Col.DATE_TAKEN, taken)
                    if (dir != actualDay) put(Col.RELATIVE_PATH, freeDirectory(name, actualDay))
                }
                if (resolver.update(uri, values, null, null) != 1) throw LinkError("无法设置拍摄日期")
            }
        }
        var place = location(uri) ?: throw LinkError("暂存文件已丢失")
        if (place.name != name) {
            val repair = ContentValues().apply {
                put(Col.RELATIVE_PATH, "${place.path}同名-${System.currentTimeMillis()}/")
                put(Col.DISPLAY_NAME, name)
            }
            resolver.update(uri, repair, null, null)
            place = location(uri) ?: throw LinkError("暂存文件已丢失")
            if (place.name != name) throw LinkError("手机相册无法保留原文件名")
        }
        return place
    }
}
