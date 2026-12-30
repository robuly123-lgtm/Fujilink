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
import studio.fujilink.R
import studio.fujilink.core.*
import studio.fujilink.data.*
import studio.fujilink.usb.CameraPort
import studio.fujilink.usb.FUJI_STILLS
import studio.fujilink.usb.PtpRefused
import studio.fujilink.preview.Segment
import studio.fujilink.preview.readExif
import java.io.IOException
import java.io.BufferedOutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// An old Room row (including a recovered journal or a content match) is never a release receipt.
internal data class Saved(val photo: Photo, val fresh: Boolean, val verifiedCapture: RemotePhoto? = null)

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
            ?: throw LinkError(tr(R.string.album_query_failed)))
            .use { c -> if (c.moveToFirst()) Location(c.getString(0), c.getString(1), c.getInt(2) == 1) else null }

    fun exists(photo: Photo): Boolean = runCatching {
        resolver.openFileDescriptor(photo.uri.toUri(), "r")?.use { it.statSize == photo.bytes } == true
    }.getOrDefault(false)

    @Synchronized private fun disk(uri: Uri, size: Long, prefixOnly: Boolean = false, header: ByteArray? = null): Digest =
        resolver.openInputStream(uri)?.use {
            hashFile(if (prefixOnly) Segment(it, size) else it, size, diskBuffer, header)
        }
            ?: throw LinkError(tr(R.string.album_reread_failed))

    // Before releasing a potentially unique RAM copy, re-open the *published* file.
    fun verifiedPublished(saved: Saved, remote: RemotePhoto): Boolean {
        val photo = saved.photo
        if (!saved.fresh || saved.verifiedCapture != remote || photo.sourceCheck != SOURCE_VERIFIED ||
            photo.original != remote.name || photo.bytes != remote.bytes) return false
        val uri = photo.uri.toUri()
        if (uri.authority != MediaStore.AUTHORITY ||
            location(uri) != Location(remote.name, photo.directory, pending = false)) return false
        val header = ByteArray(16)
        if (disk(uri, photo.bytes, header = header) != Digest(photo.bytes, photo.sha256)) return false
        if (photo.bytes < header.size || !matchesStillHeader(remote.kind(), header))
            throw LinkError(tr(R.string.still_header_mismatch))
        return true
    }

    // This guard applies only to our own
    // unpublished MediaStore allocations, including interrupted writes after process death.
    private fun discard(uri: Uri) {
        if (uri.authority == MediaStore.AUTHORITY && location(uri)?.pending == true) {
            resolver.delete(uri, "${Col.IS_PENDING} = ?", arrayOf("1"))
        }
    }

    private fun publish(uri: Uri) {
        val values = ContentValues().apply { put(Col.IS_PENDING, 0) }
        if (resolver.update(uri, values, null, null) != 1) throw LinkError(tr(R.string.album_publish_failed))
    }

    private suspend fun finishVerified(entry: PendingWrite, pending: Boolean, reread: Boolean): Photo {
        val photo = checkNotNull(entry.verified)
        val uri = entry.target.toUri()
        if (entry.target != photo.uri || uri.authority != MediaStore.AUTHORITY || photo.original != photo.displayName)
            throw IntegrityError(tr(R.string.pending_mismatch))
        if (reread) verify(Digest(photo.bytes, photo.sha256), disk(uri, photo.bytes))
        if (pending) publish(uri)
        val actual = location(uri)
        if (actual == null || actual.pending || actual.name != photo.original || actual.path != photo.directory)
            throw IntegrityError(tr(R.string.album_changed))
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
                trace(tr(R.string.trace_recovered))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                trace(tr(R.string.trace_retained, e.publicReason()))
            }
        }
    }

    private fun freeDirectory(name: String, path: String): String {
        val found = resolver.query(files, arrayOf(Col._ID), "${Col.RELATIVE_PATH}=? AND ${Col.DISPLAY_NAME}=?",
            arrayOf(path, name), null)?.use { it.moveToFirst() } ?: false
        return if (found) "$path${tr(R.string.folder_collision_name, System.currentTimeMillis())}/" else path
    }

    private fun allocate(name: String, path: String, shot: Long): Uri {
        if (!safeLeaf(name)) throw LinkError(tr(R.string.filename_unsupported))
        // Allocate a fresh row; never resolve a pre-existing file for writing.
        // Providers may add a suffix on collision. Use a separate directory when possible.
        for (attempt in 0..2) {
            val folder = if (attempt == 0) freeDirectory(name, path)
                else "$path${tr(R.string.folder_collision_attempt, System.currentTimeMillis(), attempt)}/"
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
                throw LinkError(tr(R.string.album_format_unsupported), e)
            } ?: throw LinkError(tr(R.string.album_create_failed))
            try {
                val actual = location(uri) ?: throw LinkError(tr(R.string.album_no_staging))
                if (!actual.pending) throw LinkError(tr(R.string.album_isolation_failed))
                if (actual.name == name) return uri
            } catch (e: Exception) {
                runCatching { discard(uri) }
                throw e
            }
            discard(uri)
        }
        throw LinkError(tr(R.string.filename_cannot_keep))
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
        if (!p.isReady()) throw LinkError(tr(R.string.source_not_ready))
        val context = currentCoroutineContext()
        val progress = Progress(task.key, p.name, TransferStage.COPYING, total = p.bytes, attempt = attempt)
        // A provider or Room failure after the durable journal must not cause
        // another USB download or a second publication of the same original.
        dao.verifiedWrite(task.key)?.let { write ->
            val target = location(write.target.toUri())
            if (target != null) {
                if (write.camera != p.camera || write.verified?.bytes != p.bytes || write.verified.original != p.name)
                    throw IntegrityError(tr(R.string.recovery_mismatch))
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
            val pfd = resolver.openFileDescriptor(uri, "w") ?: throw LinkError(tr(R.string.album_write_failed))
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
                        for (retry in 0..2) {
                            try {
                                val after = if (context.isActive) camera.inspect(p.handle) else null
                                if (volatile && !p.sameObject(after) && after?.isGrowingFrom(p) != true) {
                                    sourceCheck = if (after == null) SOURCE_UNAVAILABLE else SOURCE_REPLACED
                                } else {
                                    if (!p.sameObject(after)) throw IntegrityError(tr(R.string.source_changed))
                                    window.copy(p.bytes, independent::accept) { camera.reread(p, it) }
                                    source = independent.complete()
                                    sourceCheck = SOURCE_VERIFIED
                                }
                                break
                            } catch (e: PtpRefused) {
                                // A shutter press can briefly block the next read. Never splice
                                // two reads or discard contradictory data from a partial response.
                                if (retry == 2 || !context.isActive || independent.count != 0L ||
                                    !volatile || p.storage != FUJI_STILLS || camera.stillRelease == null ||
                                    e.response !in listOf(0x2019, 0xa001, 0xa002)) throw e
                                trace("${e.operation.hex()} → ${e.response.hex()} · ${retry + 1}/2")
                                delay(70L * (retry + 1))
                            }
                        }
                    } catch (e: PtpRefused) {
                        if (!volatile) throw e
                        sourceCheck = when (e.response) {
                            0x2009 -> SOURCE_UNAVAILABLE
                            0x2019, 0xa001, 0xa002 -> SOURCE_BUSY
                            0x2008, 0x200f, 0x2005 -> SOURCE_REFUSED
                            else -> throw e
                        }
                    } catch (e: TransportLost) {
                        if (!volatile) throw e
                        sourceCheck = SOURCE_DISCONNECTED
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
                    throw IntegrityError(tr(R.string.source_partial_conflict))
                fun logVerified() {
                    trace(tr(R.string.trace_verified, localizedSourceCheck(sourceCheck)))
                    trace(tr(R.string.trace_copy_timing, p.bytes, elapsed, synced - start - elapsed))
                    trace(tr(R.string.trace_reread_timing, local.diskMs, sourceMs, SystemClock.elapsedRealtime() - started))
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
                Saved(photo, true, p.takeIf { volatile && sourceCheck == SOURCE_VERIFIED && source == fromCamera })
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
                    .onFailure { trace(tr(R.string.trace_cleanup_later)) }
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
                if (resolver.update(uri, values, null, null) != 1) throw LinkError(tr(R.string.date_set_failed))
            }
        }
        var place = location(uri) ?: throw LinkError(tr(R.string.staging_lost))
        if (place.name != name) {
            val repair = ContentValues().apply {
                put(Col.RELATIVE_PATH, "${place.path}${tr(R.string.folder_collision_name, System.currentTimeMillis())}/")
                put(Col.DISPLAY_NAME, name)
            }
            resolver.update(uri, repair, null, null)
            place = location(uri) ?: throw LinkError(tr(R.string.staging_lost))
            if (place.name != name) throw LinkError(tr(R.string.album_cannot_keep_name))
        }
        return place
    }
}
