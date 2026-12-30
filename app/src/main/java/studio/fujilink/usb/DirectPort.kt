package studio.fujilink.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import studio.fujilink.R
import studio.fujilink.core.*

/** Standard USB PTP streaming plus a narrowly gated X-T5 connection profile. */
internal class DirectPort private constructor(
    private val wire: AndroidWire, private val device: UsbDevice,
    private val mode: Mode, consent: Consent?, private val trace: (String) -> Unit,
) : CameraPort {
    private val fuji = device.vendorId == FUJI_VID
    private val pipe = PtpPipe(wire, consent?.takeIf { fuji && mode == Mode.TETHER }, trace = trace)
    private lateinit var data: DeviceDataset
    private var interruptOk = true
    private var pollChanges = false
    private var refreshSlots = false
    private var readAheadAllowed = false
    private var lastHandles: Set<Int>? = null
    override lateinit var info: CameraInfo
        private set
    override var viewfinder: LiveSource? = null
        private set
    override var stillRelease: StillRelease? = null
        private set

    companion object {
        fun open(manager: UsbManager, device: UsbDevice, mode: Mode, consent: Consent?,
                 trace: (String) -> Unit, allowReadAhead: Boolean): DirectPort {
            val port = DirectPort(AndroidWire(manager, device), device, mode, consent, trace)
            try {
                port.initialize(consent)
                port.readAheadAllowed = allowReadAhead && port.fuji && mode == Mode.TETHER &&
                    device.productId == XT5_TETHER_PID && port.data.model.trim().equals("X-T5", true) &&
                    port.data.manufacturer.trim().equals("FUJIFILM", true) && port.info.usbMode == 5
                return port
            } catch (e: Exception) {
                runCatching { port.close() }
                throw e
            }
        }
    }

    private fun initialize(consent: Consent?) {
        wire.drainStale().takeIf { it > 0 }?.let { trace(tr(R.string.usb_trace_drain_stale, it)) }
        pipe.open()
        data = PtpData(pipe.data(Op.DEVICE)).device()
        trace(tr(R.string.usb_trace_device_info, data.operations.size, data.events.size))
        val camera = fingerprint(data.manufacturer, data.model, data.serial, device.vendorId)
        info = CameraInfo(
            camera, data.model.ifBlank { device.safeName() }, data.version, "USB PTP · Bulk",
            data.operations, data.events, emptyList(),
            isFuji = fuji,
        )
        refresh()
        validateMode(info, mode)
        val xt5 = fuji && mode == Mode.TETHER && info.usbMode == 5 &&
            data.model.trim().equals("X-T5", true) && data.manufacturer.trim().equals("FUJIFILM", true)
        pollChanges = xt5 && Op.PROP in data.operations && Fuji.CHANGES in data.properties
        if (pollChanges) trace(tr(R.string.usb_trace_d212_scan))
        if (consent != null && (consent.mirror || consent.cameraPriority)) {
            if (!xt5 || !data.operations.containsAll(listOf(Op.PROP_DESC, Op.PROP, Op.SET_PROP))
            ) throw ModeError(tr(R.string.usb_cannot_verify_tether_session))
            if (consent.mirror) requestOne(Fuji.MEDIA, setOf(1, 2, 3, 4))
            if (consent.cameraPriority) requestOne(Fuji.PRIORITY, setOf(1, 2))
            refresh()
            if ((consent.mirror && info.mediaRecord != 1) ||
                (consent.cameraPriority && info.priority != 1))
                throw ModeError(tr(R.string.usb_requested_setting_not_kept))
        }
        if (xt5) {
            viewfinder = pipe.xt5Viewfinder(device.productId, data, info) { info }
            stillRelease = pipe.xt5StillRelease(device.productId, data, info) { info }?.let { guarded ->
                StillRelease { photo, active ->
                    guarded.release(photo, active).also { refreshSlots = true }
                }
            }
        }
    }

    private fun requestOne(code: Int, allowed: Set<Int>) {
        val before = scalar(code)
        if (before == 1) return
        if (before !in allowed) throw ModeError(tr(R.string.usb_cannot_confirm_property, code.hex()))
        if (code !in data.properties || !PtpData(pipe.data(Op.PROP_DESC, code, limit = 256)).writableOne(code, allowed))
            throw ModeError(tr(R.string.usb_property_not_compatible, code.hex()))
        pipe.requestCameraPreference(code)
        if (scalar(code) != 1) throw ModeError(tr(R.string.usb_property_refused, code.hex()))
        trace(tr(R.string.usb_trace_property_readback, code.hex()))
    }

    private fun property(code: Int): PtpData? {
        if (Op.PROP !in data.operations || code !in data.properties ||
            (!fuji && code != Fuji.STANDARD_BATTERY)) return null
        return try { PtpData(pipe.data(Op.PROP, code, limit = 1024)) }
        catch (_: PtpRefused) { null }
    }
    private fun scalar(code: Int) = property(code)?.scalar()
    private fun freeSlots() = scalar(Fuji.FREE)?.takeIf { it in 0..65534 }

    override fun bufferChanged(): Boolean {
        if (!pollChanges) return false
        val changed = try {
            PtpData(pipe.data(Op.PROP, Fuji.CHANGES, limit = 2 + 6 * 65535)).fujiBufferChanged()
        } catch (e: PtpRefused) {
            if (e.response == 0x2019) return false
            null
        }
        if (changed == null) {
            pollChanges = false
            trace(tr(R.string.usb_trace_d212_unavailable))
        }
        if (changed == true) {
            trace(tr(R.string.usb_trace_d212_changed))
            refreshSlots = true
        }
        return changed == true
    }
    private fun battery(): Int? {
        val standard = scalar(Fuji.STANDARD_BATTERY)?.takeIf { it in 0..100 }
        if (standard != null) return standard
        val extra = property(Fuji.BATTERY) ?: return null
        return runCatching { extra.string().substringBefore(',').toIntOrNull()?.takeIf { it in 0..100 } }.getOrNull()
    }

    override fun refresh(): CameraInfo {
        val usbMode = if (fuji) scalar(Fuji.MODE) ?: info.usbMode else null
        val ids = PtpData(pipe.data(Op.STORES)).ids()
        if (ids.size > 128) throw LinkError(tr(R.string.usb_store_count_invalid))
        val stores = ids.distinct().filter { (it and 0xffff) != 0 }.map { id ->
            val store = try { PtpData(pipe.data(Op.STORE_INFO, id)).store(id, fuji) }
            catch (_: PtpRefused) { Store(id, "", null, null) }
            if (fuji && usbMode == 5)
                store.copy(volatile = id == FUJI_STILLS, live = id == FUJI_LIVE) else store
        }
        info = info.copy(
            stores = stores, battery = battery(), usbMode = usbMode,
            mediaRecord = scalar(Fuji.MEDIA), priority = scalar(Fuji.PRIORITY),
            bufferFree = freeSlots(),
        )
        return info
    }

    override fun handles(): IntArray {
        val result = linkedSetOf<Int>()
        fun list(id: Int): IntArray {
            val dataset = PtpData(pipe.data(Op.HANDLES, id, 0, 0))
            // Some bodies also report the Live handle during a catalog scan. Filter exactly
            // that reserved handle here. The final pre-deletion list is always strict.
            return if (stillRelease != null && id == FUJI_STILLS)
                dataset.stillHandles(allowLiveInScan = viewfinder != null) else dataset.ids()
        }
        try {
            for (store in info.readableStores()) result.addAll(list(store.id).asList())
        } catch (e: PtpRefused) {
            if (e.response == 0x2019 || (stillRelease != null && e.response in listOf(0xa001, 0xa002))) throw e
            // The import fallback has no store-scoped baseline and cannot grant release.
            stillRelease = null
            result.addAll(list(-1).asList())
        }
        val tethered = info.looksTethered()
        if (tethered && (refreshSlots || lastHandles != result)) {
            if (refreshSlots || lastHandles != null || result.isNotEmpty()) info = info.copy(bufferFree = freeSlots())
            refreshSlots = false
            lastHandles = result
        }
        return result.filter { it != 0 && it != -1 && !(tethered && it == FUJI_LIVE_HANDLE) }.toIntArray()
    }

    override fun inspect(handle: Int): RemotePhoto? {
        if (info.looksTethered() && handle == FUJI_LIVE_HANDLE) return null
        val obj = PtpData(pipe.data(Op.INFO, handle)).photo(info.identity, handle)
        if (isLive(fuji && info.looksTethered(), obj.storage, handle)) return null
        return obj
    }

    override fun thumb(photo: RemotePhoto): ByteArray? {
        if (Op.THUMB !in data.operations || photo.thumbBytes !in 1..MAX_THUMB.toLong()) return null
        return try { pipe.data(Op.THUMB, photo.handle, limit = MAX_THUMB) } catch (_: PtpRefused) { null }
    }

    override suspend fun stream(photo: RemotePhoto, sink: Sink) {
        readOriginal(photo, false, sink)
    }

    override suspend fun reread(photo: RemotePhoto, sink: Sink) {
        readOriginal(photo, readAheadAllowed && info.usbMode == 5 && photo.storage == FUJI_STILLS, sink)
    }

    private fun readOriginal(photo: RemotePhoto, prefetch: Boolean, sink: Sink) {
        if (!photo.isReady() || photo.bytes > 0xffff_fff2L ||
            isLive(fuji && info.looksTethered(), photo.storage, photo.handle))
            throw LinkError(tr(R.string.usb_object_not_original))
        pipe.objectStream(photo.handle, photo.bytes, prefetch, sink)
    }

    override fun disableReadAhead() {
        if (readAheadAllowed) trace(tr(R.string.usb_trace_prefetch_disabled))
        readAheadAllowed = false
    }

    override suspend fun event(waitMs: Long): CameraEvent? {
        if (!interruptOk || pipe.interrupted) return null
        return try { wire.event(waitMs) } catch (_: Exception) {
            trace(tr(R.string.usb_trace_interrupt_unavailable))
            interruptOk = false
            null
        }
    }

    override fun close() {
        val confirmed = try { pipe.close() } finally { wire.close() }
        if (!confirmed) throw LinkError(tr(R.string.usb_close_unconfirmed))
    }
}
