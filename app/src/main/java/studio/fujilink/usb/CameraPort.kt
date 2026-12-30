package studio.fujilink.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import studio.fujilink.R
import studio.fujilink.core.*
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

internal interface CameraPort : Closeable {
    val info: CameraInfo
    val viewfinder: LiveSource? get() = null
    val stillRelease: StillRelease? get() = null
    fun refresh(): CameraInfo
    fun handles(): IntArray
    fun inspect(handle: Int): RemotePhoto?
    fun thumb(photo: RemotePhoto): ByteArray?
    suspend fun stream(photo: RemotePhoto, sink: Sink)
    suspend fun reread(photo: RemotePhoto, sink: Sink) = stream(photo, sink)
    fun disableReadAhead() {}
    suspend fun event(waitMs: Long): CameraEvent?
    fun bufferChanged(): Boolean = false
}

/** The USB owner calls this only after publication and complete, matching reads of this capture. */
internal fun interface StillRelease {
    fun release(photo: RemotePhoto, active: () -> Boolean): Boolean
}

/** D20C controls SD recording of future tethered captures, independently of RAM cleanup. */
internal enum class RecordingTarget(val mediaRecord: Int?) {
    UNCHANGED(null), PHONE_AND_CARD(1), PHONE_ONLY(4);

    fun accepts(actual: Int?) = mediaRecord == null || mediaRecord == actual

    fun mismatch(actual: Int?): String = if (actual == null)
        tr(R.string.usb_cannot_confirm_property, Fuji.MEDIA.hex())
    else tr(R.string.usb_requested_setting_not_kept)
}

/** Only the first PTP session can use these choices, even if the same cable stays connected. */
internal class Consent(
    val recording: RecordingTarget = RecordingTarget.UNCHANGED,
    val cameraPriority: Boolean = false, val monitor: Boolean = false,
    /** User allowed removing only the transient X-T5 live preview object after each frame. */
    val previewCleanup: Boolean = false,
    val releaseStills: Boolean = false,
) {
    val requestsSettings get() = recording != RecordingTarget.UNCHANGED || cameraPriority
    private var claimed = false
    @Synchronized fun claim(): Consent? {
        if (claimed) return null
        claimed = true
        return this
    }
    fun verifySettings(info: CameraInfo, reopened: Boolean) {
        if (!recording.accepts(info.mediaRecord) || (cameraPriority && info.priority != 1))
            throw ModeError(when {
                reopened -> tr(R.string.usb_reopen_settings_unconfirmed)
                !recording.accepts(info.mediaRecord) -> recording.mismatch(info.mediaRecord)
                info.priority == null -> tr(R.string.usb_cannot_confirm_property, Fuji.PRIORITY.hex())
                else -> tr(R.string.usb_requested_setting_not_kept)
            })
    }
}

internal fun UsbDevice.interfaces() = (0 until interfaceCount).map { getInterface(it) }
internal fun UsbInterface.endpoints() = (0 until endpointCount).map { getEndpoint(it) }
internal fun UsbDevice.ptp() = interfaces().firstOrNull {
    it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE ||
        (it.interfaceClass == 255 && it.interfaceSubclass == 255 && it.interfaceProtocol == 0 && it.name == "MTP")
}
internal fun UsbDevice.candidate() = vendorId == FUJI_VID || ptp() != null
internal fun UsbDevice.safeName() = productName?.take(60)?.takeIf { it.isNotBlank() }
    ?: if (vendorId == FUJI_VID) "FUJIFILM USB" else tr(R.string.usb_camera_generic)

internal class AndroidWire(manager: UsbManager, device: UsbDevice) : Wire, BulkQueue, Closeable {
    private val intf = device.ptp() ?: throw ModeError(tr(R.string.usb_no_ptp_interface))
    private fun endpoint(type: Int, direction: Int) =
        intf.endpoints().firstOrNull { it.type == type && it.direction == direction }
    private val input = endpoint(UsbConstants.USB_ENDPOINT_XFER_BULK, UsbConstants.USB_DIR_IN)
        ?: throw LinkError(tr(R.string.usb_no_bulk_in))
    private val output = endpoint(UsbConstants.USB_ENDPOINT_XFER_BULK, UsbConstants.USB_DIR_OUT)
        ?: throw LinkError(tr(R.string.usb_no_bulk_out))
    private val interrupt = endpoint(UsbConstants.USB_ENDPOINT_XFER_INT, UsbConstants.USB_DIR_IN)
    override val packet = input.maxPacketSize.also {
        if (it !in 16..1024) throw LinkError(tr(R.string.usb_packet_size_unsupported))
    }
    private val connection: UsbDeviceConnection = manager.openDevice(device) ?: throw TransportLost(tr(R.string.usb_open_failed))
    private val eventBuffer = ByteBuffer.allocateDirect(64)
    private var request: UsbRequest? = null
    private val completions = UsbCompletions<UsbRequest>()
    private val slots = arrayOfNulls<UsbRequest>(BulkReadAhead.DEPTH)
    override val readAhead by lazy(LazyThreadSafetyMode.NONE) { BulkReadAhead(this) }

    init {
        if (!connection.claimInterface(intf, true)) {
            connection.close()
            throw TransportLost(tr(R.string.usb_interface_busy))
        }
    }

    override fun send(data: ByteArray) {
        if (connection.bulkTransfer(output, data, data.size, 4_000) != data.size) {
            throw TransportLost(tr(R.string.usb_bulk_write_timeout))
        }
    }
    override fun receive(data: ByteArray, length: Int): Int =
        connection.bulkTransfer(input, data, length, 7_000)

    /**
     * Discard bytes still queued on the IN endpoint by a transfer that was aborted
     * on an earlier connection (for example after a timeout). Some cameras keep
     * streaming the old data phase; without this drain the next OpenSession would
     * read that stale data as its response. Stops at the first idle interval.
     */
    fun drainStale(): Int {
        val scratch = ByteArray(BULK_BYTES)
        val deadline = android.os.SystemClock.elapsedRealtime() + 2_500
        var total = 0
        var zeroPacket = false
        while (total < 256 * 1024 * 1024 && android.os.SystemClock.elapsedRealtime() < deadline) {
            val n = connection.bulkTransfer(input, scratch, scratch.size, 40)
            if (n < 0 || (n == 0 && zeroPacket)) return total
            // A zero packet can end the data phase before the previous response.
            zeroPacket = n == 0
            total += n
        }
        throw TransportLost(tr(R.string.usb_stale_not_drained))
    }

    override fun submit(slot: Int, buffer: ByteBuffer): Boolean {
        val transfer = slots[slot] ?: UsbRequest().also {
            if (!it.initialize(connection, input)) { it.close(); return false }
            slots[slot] = it
        }
        if (!transfer.queue(buffer)) return false
        completions.queuedBulk(slot, transfer)
        return true
    }

    override fun awaitSlot(): Int {
        val deadline = android.os.SystemClock.elapsedRealtime() + 7_000
        while (true) {
            val left = deadline - android.os.SystemClock.elapsedRealtime()
            if (left <= 0) throw TransportLost(tr(R.string.usb_prefetch_timeout))
            val done = connection.requestWait(left) ?: throw TransportLost(tr(R.string.usb_prefetch_invalid))
            completions.complete(done)?.let { return it }
        }
    }

    fun event(waitMs: Long): CameraEvent? {
        val ep: UsbEndpoint = interrupt ?: return null
        val current = request ?: UsbRequest().also {
            if (!it.initialize(connection, ep)) { it.close(); throw LinkError(tr(R.string.usb_interrupt_unavailable)) }
            request = it
        }
        if (completions.needsEvent) {
            eventBuffer.clear()
            if (!current.queue(eventBuffer)) throw LinkError(tr(R.string.usb_event_queue_failed))
            completions.queuedEvent(current)
        }
        if (!completions.eventReady) {
            val done = try { connection.requestWait(waitMs) } catch (_: TimeoutException) { return null }
            if (done !== current) throw LinkError(tr(R.string.usb_event_request_error))
            completions.complete(current)
        }
        completions.consumeEvent()
        val n = eventBuffer.position()
        val data = ByteArray(n)
        eventBuffer.flip()
        eventBuffer.get(data)
        return parseEvent(data, n)
    }

    override fun close() {
        val outstanding = completions.outstanding()
        outstanding.forEach { runCatching { it.cancel() } }
        val deadline = android.os.SystemClock.elapsedRealtime() + 200
        while (outstanding.isNotEmpty()) {
            val left = deadline - android.os.SystemClock.elapsedRealtime()
            if (left <= 0) break
            val done = runCatching { connection.requestWait(left) }.getOrNull() ?: break
            if (!outstanding.remove(done)) break
        }
        try {
            runCatching { connection.releaseInterface(intf) }
            connection.close()
        } finally {
            request?.let { runCatching { it.close() } }
            slots.filterNotNull().forEach { runCatching { it.close() } }
        }
    }
}

internal class NeedsTether : LinkError(tr(R.string.usb_needs_tether))

internal fun validateMode(info: CameraInfo, mode: Mode) {
    if (info.usbMode == 6 || info.usbMode == 8)
        throw ModeError(tr(R.string.usb_raw_or_network_mode))
    if (mode == Mode.READER && info.looksTethered()) throw NeedsTether()
    if (mode == Mode.TETHER && info.isFuji && !info.looksTethered())
        throw ModeError(tr(R.string.usb_tether_not_confirmed), Mode.READER)
    if (mode == Mode.TETHER && !info.isFuji && 0x100e !in info.operations && 0x101c !in info.operations)
        throw ModeError(tr(R.string.usb_no_tether_capability), Mode.READER)
    if (info.readableStores().isEmpty()) throw ModeError(tr(R.string.usb_no_readable_storage))
}

internal fun openCamera(
    manager: UsbManager, device: UsbDevice, options: Options, consent: Consent?,
    trace: (String) -> Unit, firstConnection: Boolean, active: () -> Boolean,
): CameraPort {
    if (!manager.hasPermission(device)) throw LinkError(tr(R.string.usb_permission_expired))
    if (device.ptp() == null) throw ModeError(tr(R.string.usb_no_ptp_mtp_interface))
    if (options.mode == Mode.TETHER && consent == null) throw NeedsTether()
    val fuji = device.vendorId == FUJI_VID
    if (consent?.requestsSettings == true &&
        (!fuji || device.productId != XT5_TETHER_PID || options.mode != Mode.TETHER || !firstConnection))
        throw ModeError(tr(R.string.usb_optional_requests_only_xt5))
    // MtpDevice.open() sends OpenSession itself. Probe Fuji capabilities without opening
    // a session first, so a tether PID cannot silently slip through the reader workflow.
    if (options.mode == Mode.READER && fuji) {
        val probe = runCatching {
            AndroidWire(manager, device).use { bus ->
                PtpData(PtpPipe(bus, trace = trace).data(Op.DEVICE)).device()
            }
        }.getOrNull()
        trace(tr(R.string.usb_probe_trace, tr(if (probe == null) R.string.usb_probe_unavailable else R.string.usb_probe_read)))
        if (probe?.likelyTether() == true ||
            (probe == null && device.productId == XT5_TETHER_PID)) throw NeedsTether()
    }
    if (!options.forcePtp && !(fuji && options.mode == Mode.TETHER)) {
        try {
            return MtpPort.open(manager, device, options.mode, trace)
        } catch (e: Exception) {
            if (e is NeedsTether || e is ModeError || e is SecurityException) throw e
            trace(tr(R.string.usb_trace_mtp_fallback, e.publicReason()))
        }
    }
    return DirectPort.open(manager, device, options.mode, consent, trace, firstConnection && !options.forcePtp, active)
}
