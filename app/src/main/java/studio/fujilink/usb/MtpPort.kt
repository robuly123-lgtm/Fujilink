package studio.fujilink.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.mtp.MtpDevice
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.*
import studio.fujilink.R
import studio.fujilink.core.*
import java.io.IOException

/** Android's public MtpDevice is the primary card reader. No JNI or unbounded getObject(). */
internal class MtpPort private constructor(
    private val mtp: MtpDevice, private val device: UsbDevice, private val trace: (String) -> Unit
) : CameraPort {
    private var eventsEnabled = true
    private var allowPartial = true
    private val partialBuffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(1024 * 1024) }
    private val pipeBuffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(128 * 1024) }
    private val fuji = device.vendorId == FUJI_VID
    override lateinit var info: CameraInfo
        private set

    companion object {
        fun open(manager: UsbManager, device: UsbDevice, mode: Mode, trace: (String) -> Unit): MtpPort {
            val port = MtpPort(MtpDevice(device), device, trace)
            val connection = manager.openDevice(device) ?: throw TransportLost(tr(R.string.usb_mtp_connection_failed))
            try {
                if (!port.mtp.open(connection)) throw TransportLost(tr(R.string.usb_mtp_open_failed))
                port.initialize(mode)
                return port
            } catch (e: Exception) {
                port.close()
                connection.close()
                throw e
            }
        }
    }

    private fun initialize(mode: Mode) {
        val d = mtp.deviceInfo ?: throw TransportLost(tr(R.string.usb_mtp_device_info_failed))
        info = CameraInfo(
            fingerprint(d.manufacturer.orEmpty(), d.model.orEmpty(), d.serialNumber.orEmpty(), device.vendorId),
            d.model?.takeIf { it.isNotBlank() } ?: device.safeName(), d.version.orEmpty(), "Android MTP / PTP",
            d.operationsSupported?.toSet().orEmpty(), d.eventsSupported?.toSet().orEmpty(),
            emptyList(), isFuji = fuji,
        )
        trace(tr(R.string.usb_trace_mtp_open, info.operations.size, info.events.size))
        refresh()
        validateMode(info, mode)
    }

    override fun refresh(): CameraInfo {
        val ids = mtp.storageIds ?: throw TransportLost(tr(R.string.usb_mtp_storage_list_failed))
        if (ids.size > 128) throw LinkError(tr(R.string.usb_store_count_invalid))
        val stores = ids.distinct().filter { (it and 0xffff) != 0 }.map { id ->
            val s = mtp.getStorageInfo(id)
            val name = s?.description.orEmpty()
            Store(
                id, name, s?.freeSpace?.takeIf { it >= 0 }, s?.maxCapacity?.takeIf { it > 0 },
                fuji && id == FUJI_STILLS && name.equals("Still", true),
                fuji && id == FUJI_LIVE && name.equals("Live", true),
            )
        }
        info = info.copy(stores = stores)
        return info
    }

    override fun handles(): IntArray {
        val ids = linkedSetOf<Int>()
        for (store in info.readableStores()) {
            val all = mtp.getObjectHandles(store.id, 0, 0)
            if (all != null) ids.addAll(all.asList()) else {
                val fallback = mtp.getObjectHandles(-1, 0, 0)
                    ?: throw TransportLost(tr(R.string.usb_mtp_list_objects_failed))
                ids.addAll(fallback.asList())
                break
            }
        }
        val tethered = info.looksTethered()
        return ids.filter { it != 0 && it != -1 && !(tethered && it == FUJI_LIVE_HANDLE) }.toIntArray()
    }

    override fun inspect(handle: Int): RemotePhoto? {
        val m = mtp.getObjectInfo(handle) ?: return null
        if (isLive(fuji && info.looksTethered(), m.storageId, handle)) return null
        return RemotePhoto(
            info.identity, m.storageId, handle, m.parent, m.name.orEmpty(), m.compressedSizeLong,
            m.dateCreated.coerceAtLeast(0), m.dateModified.coerceAtLeast(0), m.format,
            m.imagePixWidthLong.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
            m.imagePixHeightLong.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), m.thumbCompressedSizeLong
        )
    }

    override fun thumb(photo: RemotePhoto): ByteArray? {
        if (photo.thumbBytes !in 1..MAX_THUMB.toLong() || Op.THUMB !in info.operations) return null
        return mtp.getThumbnail(photo.handle)?.takeIf { it.size <= MAX_THUMB }
    }

    override suspend fun stream(photo: RemotePhoto, sink: Sink) {
        if (!photo.isReady()) throw LinkError(tr(R.string.usb_photo_not_written))
        if (allowPartial && Op.PARTIAL in info.operations && photo.bytes <= 0xffff_ffffL) {
            val block = partialBuffer
            var offset = 0L
            trace("MTP GetPartialObject 0x101B")
            while (offset < photo.bytes) {
                currentCoroutineContext().ensureActive()
                val wanted = minOf(block.size.toLong(), photo.bytes - offset)
                val received = try { mtp.getPartialObject(photo.handle, offset, wanted, block) }
                catch (_: IOException) { -1L }
                if (received !in 1..wanted) {
                    allowPartial = false
                    trace(tr(R.string.usb_trace_partial_incompatible))
                    if (offset != 0L) throw IntegrityError(tr(R.string.usb_partial_interrupted))
                    break
                }
                sink(block, 0, received.toInt())
                offset += received
            }
            if (offset == photo.bytes) return
        }
        pipeObject(photo.handle, sink)
    }

    /**
     * AOSP importFile(fd) writes sequentially. A bounded OS pipe lets us hash the
     * original USB stream and measure progress even without GetPartialObject.
     * The producer is the only USB caller until it has returned and closed its end.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun pipeObject(handle: Int, sink: Sink) = coroutineScope {
        trace(tr(R.string.usb_trace_mtp_pipe))
        val (read, write) = ParcelFileDescriptor.createPipe()
        val producer = async(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            write.use { mtp.importFile(handle, it) }
        }
        var failure: Exception? = null
        ParcelFileDescriptor.AutoCloseInputStream(read).use { input ->
            val buffer = pipeBuffer
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (failure == null && count > 0) {
                    try { sink(buffer, 0, count) } catch (e: Exception) { failure = e }
                }
            }
        }
        val ok = producer.await()
        failure?.let { throw it }
        if (!ok) throw LinkError(tr(R.string.usb_mtp_original_interrupted))
    }

    // Keep native event requests strictly outside bulk transfers. Some Android USB
    // stacks share the request completion queue between bulk and interrupt endpoints.
    override suspend fun event(waitMs: Long): CameraEvent? = coroutineScope {
        if (!eventsEnabled || info.events.isEmpty()) return@coroutineScope null
        val signal = CancellationSignal()
        val timer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { delay(waitMs) } finally { signal.cancel() }
        }
        try {
            val ev = mtp.readEvent(signal)
            CameraEvent(ev.eventCode, ev.parameter1)
        } catch (_: OperationCanceledException) {
            null
        } catch (_: IOException) {
            if (!signal.isCanceled) {
                trace(tr(R.string.usb_trace_mtp_events_unavailable))
                eventsEnabled = false
            }
            null
        } finally { timer.cancelAndJoin() }
    }

    override fun close() = mtp.close()
}
