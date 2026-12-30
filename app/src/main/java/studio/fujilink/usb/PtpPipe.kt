package studio.fujilink.usb

import studio.fujilink.R
import studio.fujilink.core.*
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.nio.ByteBuffer

internal interface Wire {
    val packet: Int
    val readAhead: BulkReadAhead? get() = null
    fun send(data: ByteArray)
    fun receive(data: ByteArray, length: Int): Int
}

internal typealias Sink = (ByteArray, Int, Int) -> Unit

/**
 * One owner for the command/data/response sequence. Bulk IN is packet aligned, including
 * cameras which send the 12-byte header in its own short packet. No object-sized allocation.
 */
internal class PtpPipe(
    private val wire: Wire, consent: Consent? = null,
    private val pause: (Long) -> Unit = { Thread.sleep(it) }, private val trace: (String) -> Unit,
) {
    private val grant = consent?.claim()
    private var preferencesAvailable = grant?.requestsSettings == true
    private val allowMonitor = consent?.monitor == true
    private var allowPreviewCleanup = grant?.previewCleanup == true && allowMonitor
    private var allowStillRelease = grant?.releaseStills == true
    private var previewTransaction: Int? = null
    private var stopUnconfirmed = false
    private var checkPreviewBeforeRelease = false
    // 16 KiB worked on the tested X-T5 / Android combination; larger reads failed there.
    private val buffer = ByteArray(BULK_BYTES)
    private var transaction = 1
    private var session = false
    private var poisoned = false
    val interrupted get() = poisoned

    private fun command(op: Int, args: IntArray): Int {
        if (poisoned) throw TransportLost(tr(R.string.ptp_session_interrupted))
        require(args.size <= 5 && (session || op == Op.DEVICE || op == Op.OPEN || op == Op.CLOSE))
        val id = if (session) transaction++ else 0
        val bytes = ByteBuffer.allocate(12 + 4 * args.size).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putInt(bytes.capacity()).putShort(1).putShort(op.toShort()).putInt(id)
        args.forEach { bytes.putInt(it) }
        send(bytes.array())
        return id
    }

    private fun send(bytes: ByteArray) {
        try {
            wire.send(bytes)
        } catch (e: TransportLost) {
            // A short write may have left a partial command or data phase on the bus.
            poisoned = true
            throw e
        } catch (e: Exception) {
            poisoned = true
            throw TransportLost(tr(R.string.usb_bulk_write_interrupted), e)
        }
    }

    private fun packet(max: Int): Int {
        repeat(3) {
            val n = try { wire.receive(buffer, max) } catch (e: Exception) {
                poisoned = true
                throw TransportLost(tr(R.string.usb_bulk_read_interrupted), e)
            }
            if (n < 0 || n > max) broken(tr(R.string.usb_bulk_read_failed))
            if (n > 0) return n
        }
        broken(tr(R.string.usb_zero_packets))
    }

    private fun broken(reason: String): Nothing {
        poisoned = true
        throw TransportLost(reason)
    }

    private fun response(op: Int, id: Int, n: Int = packet(wire.packet)) {
        if (n !in 12..32) {
            trace(tr(R.string.ptp_trace_response_length, op.hex(), n))
            broken(tr(R.string.ptp_response_length_invalid))
        }
        val b = PtpData(buffer)
        if (b.i32() != n || b.u16() != 3) broken(tr(R.string.ptp_response_type_invalid))
        val code = b.u16()
        if (b.i32() != id) broken(tr(R.string.ptp_response_tx_mismatch))
        if (code != 0x2001) {
            trace("${op.hex()} → ${code.hex()}")
            throw PtpRefused(op, code)
        }
    }

    fun open() {
        try {
            response(Op.OPEN, command(Op.OPEN, intArrayOf(1)))
        } catch (e: PtpRefused) {
            if (e.response != 0x201E) throw e
            // A previous app run or an interrupted transfer may have left a session
            // open on the camera. Closing that stale session is safe and lets the new
            // connection start without requiring a physical cable unplug.
            trace(tr(R.string.ptp_trace_open_occupied))
            try { response(Op.CLOSE, command(Op.CLOSE, intArrayOf())) }
            catch (e2: PtpRefused) { trace(tr(R.string.ptp_trace_old_close_unconfirmed, e2.response.hex())) }
            response(Op.OPEN, command(Op.OPEN, intArrayOf(1)))
        }
        session = true
        trace("OpenSession 0x1002 · OK")
    }

    fun close(): Boolean {
        preferencesAvailable = false
        allowPreviewCleanup = false
        allowStillRelease = false
        if (!session) return !poisoned
        if (!poisoned) runCatching { stopPreview() }
        val closed = !poisoned && runCatching { response(Op.CLOSE, command(Op.CLOSE, intArrayOf())) }.isSuccess
        session = false
        trace(if (closed) "CloseSession 0x1003 · OK" else tr(R.string.ptp_close_unconfirmed))
        return closed && !stopUnconfirmed
    }

    fun data(op: Int, vararg args: Int, limit: Int = MAX_DATASET): ByteArray {
        require(op != Op.OBJECT && limit in 1..MAX_DATASET)
        val out = ByteArrayOutputStream()
        receive(op, args, limit.toLong(), sink = out::write)
        return out.toByteArray()
    }

    fun objectStream(handle: Int, expected: Long, sink: Sink) {
        objectStream(handle, expected, false, sink)
    }

    fun objectStream(handle: Int, expected: Long, prefetch: Boolean, sink: Sink) {
        require(expected in 1..0xffff_fff2L)
        val ahead = if (prefetch && handle != FUJI_LIVE_HANDLE && expected >= BulkReadAhead.MIN_BYTES &&
            BULK_BYTES % wire.packet == 0) wire.readAhead?.takeIf { it.enabled } else null
        trace(if (ahead == null) "GetObject 0x1009" else tr(R.string.ptp_trace_prefetch))
        receive(Op.OBJECT, intArrayOf(handle), expected, ahead, sink)
    }

    /** No wildcard, card, Live or arbitrary object operation. Only DirectPort in tether mode binds this. */
    fun xt5StillRelease(productId: Int, device: DeviceDataset, info: CameraInfo,
                        current: () -> CameraInfo = { info }): StillRelease? {
        fun eligible(camera: CameraInfo) = camera.identity == info.identity && camera.isFuji &&
            camera.model.trim().equals("X-T5", true) && camera.usbMode == 5 &&
            camera.readableStores().singleOrNull()?.let {
                it.id == FUJI_STILLS && it.volatile && it.confirmedStillRam
            } == true
        if (!allowStillRelease || preferencesAvailable || productId != XT5_TETHER_PID || !eligible(info) ||
            (grant?.recording?.mediaRecord != null && (Fuji.MEDIA !in device.properties ||
                !grant.recording.accepts(info.mediaRecord))) ||
            !device.manufacturer.trim().equals("FUJIFILM", true) || !device.model.trim().equals("X-T5", true) ||
            Fuji.MODE !in device.properties || !device.operations.containsAll(listOf(Op.PROP, Op.STORE_INFO,
                Op.HANDLES, Op.INFO, Op.OBJECT, Op.DELETE))) return null
        return StillRelease { photo, active ->
            fun ready() = session && !poisoned && allowStillRelease && previewTransaction == null &&
                !stopUnconfirmed && eligible(current()) && active()
            if (!ready() || photo.camera != info.identity || photo.storage != FUJI_STILLS || photo.handle <= 0 ||
                !photo.isReady() || !photo.knownStillFormat()) return@StillRelease false
            if (checkPreviewBeforeRelease) {
                // Give the camera a bounded chance to retire a frame that was in flight
                // at shutter time. Only retry the read; never retry either kind of delete.
                for (attempt in 0..2) {
                    if (!ready()) return@StillRelease false
                    val state = previewAtCapture(photo.handle)
                    if (state == PreviewState.ABSENT) break
                    if (state == PreviewState.UNKNOWN || attempt == 2) {
                        trace("Still RAM · 0x1007 Live=$state")
                        if (state == PreviewState.PRESENT || state == PreviewState.BUSY)
                            throw LinkError(tr(R.string.live_stop_unconfirmed))
                        return@StillRelease false
                    }
                    pause(60L * (attempt + 1))
                }
                checkPreviewBeforeRelease = false
            }

            // Never rely on a cached mode, the relaxed import heuristics, or a global (-1) listing.
            // A busy response to a read can be retried. Never repeat a DeleteObject command.
            for (attempt in 0..2) {
                try {
                    if (!ready()) return@StillRelease false
                    if (PtpData(data(Op.PROP, Fuji.MODE)).scalar() != 5 ||
                        !PtpData(data(Op.STORE_INFO, FUJI_STILLS)).store(FUJI_STILLS, true).confirmedStillRam)
                        throw LinkError(tr(R.string.still_ram_changed))
                    grant?.recording?.mediaRecord?.let { expected ->
                        val actual = readPreference(Fuji.MEDIA)
                        if (actual != expected) {
                            trace("0x1015 · ${tr(R.string.diag_media_record, actual?.toString() ?: "?")}")
                            throw LinkError(grant.recording.mismatch(actual))
                        }
                    }
                    val listed = PtpData(data(Op.HANDLES, FUJI_STILLS, 0, 0)).stillHandles()
                    if (photo.handle !in listed) throw LinkError(tr(R.string.still_changed))
                    // Some Fuji bodies remove the oldest buffer entry regardless of the argument.
                    // Never skip an earlier entry, including a protected or pre-session capture.
                    if (listed.first() != photo.handle) throw LinkError(tr(R.string.still_not_first))
                    val exact = PtpData(data(Op.INFO, photo.handle)).objectInfo(info.identity, photo.handle)
                    trace("Still RAM · 0x1008 · ObjectFormat=${exact.photo.format.hex()} " +
                        "ProtectionStatus=${exact.protection.hex()} AssociationType=${exact.associationType.hex()}")
                    if (exact.protection != 0) throw LinkError(tr(R.string.still_protected, exact.protection.hex()))
                    // ObjectFormat 0x3001 denotes an association. Fuji also fills AssociationType
                    // on ordinary images (e.g. JPEG 7, RAF 1). Require the exact verified image.
                    if (photo != exact.photo || !exact.photo.knownStillFormat())
                        throw LinkError(tr(R.string.still_changed))
                    break
                } catch (e: PtpRefused) {
                    if (attempt == 2 || e.response !in listOf(0x2019, 0xa001, 0xa002)) throw e
                    pause(80L * (attempt + 1))
                }
            }
            if (!ready()) return@StillRelease false
            try {
                response(Op.DELETE, command(Op.DELETE, intArrayOf(photo.handle, 0)))
            } catch (e: Exception) {
                allowStillRelease = false
                throw e
            }
            true
        }
    }

    private fun RemotePhoto.knownStillFormat() = when (kind()) {
        MediaKind.JPEG -> format == 0x3801 || format == 0x3808
        MediaKind.RAF -> format == 0xb103 || format == 0x3800
        MediaKind.HEIF -> format == 0x3812 || format == 0xb110
        else -> false
    }

    // Fuji uses OpenCapture for USB live view. Never expose this as a generic PTP operation.
    // Continuous refresh needs the transient preview object removed after every frame
    // (as libgphoto2 does); that is allowed only when the user granted previewCleanup
    // and only for handle 0x80000001 inside the validated Live store.
    fun xt5Viewfinder(productId: Int, data: DeviceDataset, info: CameraInfo,
                      current: () -> CameraInfo = { info }): LiveSource? {
        if (!allowMonitor || !info.isFuji || productId != XT5_TETHER_PID || info.usbMode != 5 ||
            !data.manufacturer.trim().equals("FUJIFILM", true) || !data.model.trim().equals("X-T5", true) ||
            Fuji.MODE !in data.properties || info.stores.none { it.live && it.id == FUJI_LIVE } ||
            !data.operations.containsAll(listOf(START_PREVIEW, STOP_PREVIEW, Op.INFO, Op.OBJECT))) return null
        val cleanup = Op.DELETE in data.operations && allowPreviewCleanup
        trace(tr(if (cleanup) R.string.ptp_trace_live_cleanup_allowed else R.string.ptp_trace_live_readonly))
        return object : LiveSource {
            private var previousReleased = false
            private var announcedFirstFrame = false
            private var announcedRefresh = false
            private var cleanableFrame = true
            override var newObjectPerRead = false
                private set
            override val previewCleanupActive get() = cleanup && allowPreviewCleanup && cleanableFrame
            override fun read(): ByteArray? {
                val camera = current()
                if (stopUnconfirmed || camera.identity != info.identity || !camera.isFuji || camera.usbMode != 5 ||
                    camera.stores.none { it.live && it.id == FUJI_LIVE })
                    throw LinkError(tr(R.string.live_state_changed))
                if (previewTransaction == null) {
                    previousReleased = false
                    announcedFirstFrame = false
                    announcedRefresh = false
                    val id = command(START_PREVIEW, intArrayOf(0, 0))
                    // A refusal leaves no preview to stop. Let LiveMonitor retry A001/A002/2019
                    // briefly; the camera can be in image review or still writing a shot.
                    response(START_PREVIEW, id)
                    previewTransaction = id
                    trace(tr(R.string.ptp_trace_live_requested))
                }
                return try {
                    val infoData = PtpData(data(Op.INFO, FUJI_LIVE_HANDLE, limit = 16 * 1024))
                    if (infoData.i32() != FUJI_LIVE)
                        throw LinkError(tr(R.string.live_object_wrong_store))
                    val format = infoData.u16()
                    val protection = infoData.u16()
                    if (format != 0x3801 && format != 0x3808 && format != 0x3800 && format != 0x3000)
                        throw LinkError(tr(R.string.live_object_bad_format))
                    val size = infoData.u32()
                    if (size == 0L) return null
                    if (size !in 4L..MAX_THUMB.toLong()) throw LinkError(tr(R.string.live_frame_size_invalid))
                    val jpeg = ByteArray(size.toInt())
                    var offset = 0
                    receive(Op.OBJECT, intArrayOf(FUJI_LIVE_HANDLE), size) { bytes, start, count ->
                        bytes.copyInto(jpeg, offset, start, start + count)
                        offset += count
                    }
                    if (!validPreview(jpeg))
                        throw LinkError(tr(R.string.live_frame_jpeg_invalid))
                    newObjectPerRead = previousReleased
                    cleanableFrame = protection == 0 && (format == 0x3801 || format == 0x3808)
                    previousReleased = previewCleanupActive && cleanupPreview()
                    if (!announcedFirstFrame) {
                        announcedFirstFrame = true
                        trace("Live · ObjectFormat=${format.hex()} ProtectionStatus=${protection.hex()} " +
                            "0x100B=${if (previousReleased) "OK" else "—"}")
                        trace(tr(R.string.ptp_trace_live_first_frame, size))
                    } else if (newObjectPerRead && !announcedRefresh) {
                        announcedRefresh = true
                        trace("Live · 0x100B → 0x1009 OK")
                    }
                    jpeg
                } catch (e: PtpRefused) {
                    // Immediately after OpenCapture or cleanup the body can report that the
                    // preview handle does not exist yet. Poll until LiveMonitor's deadline;
                    // an actual object is still validated before it is read or cleaned up.
                    if (e.response in listOf(0x2008, 0x2009, 0x2019, 0x200f)) null else throw e
                }
            }
            override fun stop() = stopPreview()
            override fun stopForCapture(photo: RemotePhoto) {
                val camera = current()
                val shutter = photo.camera == info.identity && camera.identity == info.identity &&
                    camera.isFuji && camera.usbMode == 5 && photo.storage == FUJI_STILLS &&
                    photo.handle > 0 && photo.isReady() && Op.HANDLES in data.operations &&
                    camera.stores.any { it.live && it.id == FUJI_LIVE } &&
                    camera.stores.any { it.volatile && it.id == FUJI_STILLS }
                // A new Live JPEG may have arrived between the last read and ObjectAdded.
                // Consume at most that one already-listed frame *within* the running
                // OpenCapture, under its own grant and all normal frame checks. Never
                // reopen a capture here, or clean anything after an uncertain stop.
                if (shutter && previewTransaction != null && !stopUnconfirmed && previousReleased &&
                    previewCleanupActive && allowStillRelease && camera.readableStores().singleOrNull()?.confirmedStillRam == true &&
                    previewAtCapture(photo.handle) == PreviewState.PRESENT) {
                    try {
                        if (read() != null && previousReleased) trace("Live · 0x80000001 → 0x100B OK · 0x1018")
                    } catch (e: TransportLost) {
                        throw e
                    } catch (e: LinkError) {
                        trace(e.detail)
                    }
                }
                stopPreview(if (shutter) photo.handle else null)
            }
        }
    }

    private fun cleanupPreview(): Boolean {
        // Authorized by the per-connection consent: remove only the transient live
        // preview object (0x80000001 in the Live store) right after its JPEG was
        // validated. This grant gives no access to the separate Still RAM operation.
        check(allowPreviewCleanup && previewTransaction != null && !stopUnconfirmed)
        val id = command(Op.DELETE, intArrayOf(FUJI_LIVE_HANDLE, 0))
        try {
            response(Op.DELETE, id)
            return true
        } catch (e: PtpRefused) {
            allowPreviewCleanup = false
            trace(tr(R.string.ptp_trace_preview_cleanup_refused, e.response.hex()))
            return false
        }
    }

    private enum class PreviewState { ABSENT, PRESENT, BUSY, UNKNOWN }

    // Require the expected capture and an exact, well-formed list. Distinguish a
    // retiring Live object from an unknown handle, missing photo or malformed reply.
    private fun previewAtCapture(handle: Int): PreviewState = try {
        val list = data(Op.HANDLES, -1, 0, 0, limit = 16 * 1024)
        val objects = PtpData(list).captureHandles(allowLive = true)
        when {
            handle !in objects -> PreviewState.UNKNOWN
            FUJI_LIVE_HANDLE in objects -> PreviewState.PRESENT
            else -> PreviewState.ABSENT
        }
    } catch (e: TransportLost) {
        throw e
    } catch (e: PtpRefused) {
        if (e.response in listOf(0x2019, 0xa001, 0xa002)) PreviewState.BUSY else PreviewState.UNKNOWN
    } catch (_: LinkError) {
        PreviewState.UNKNOWN
    }

    private fun stopPreview(captureHandle: Int? = null) {
        val id = previewTransaction ?: return
        if (poisoned) return
        // A physical shutter can retire the Live object before TerminateOpenCapture.
        // Only that path tries the X-T5 Live handle. Normal stops keep their proven order.
        if (captureHandle != null) {
            stopUnconfirmed = true
            trace("X-T5 · 0x1018(0x80000001)")
            try {
                response(STOP_PREVIEW, command(STOP_PREVIEW, intArrayOf(FUJI_LIVE_HANDLE)))
                finishPreview()
                return
            } catch (e: PtpRefused) {
                if (e.response == 0xa002 && previewAtCapture(captureHandle) == PreviewState.ABSENT) {
                    finishPreview(displaced = true)
                    return
                }
                // An unsupported parameter can still be followed by the standard stop.
                if (e.response !in listOf(0x201d, 0x2019, 0xa001, 0xa002)) throw e
            }
        }
        val parameters = listOf(id, 0).distinct()
        for (round in 0..1) {
            if (round > 0) pause(STOP_RETRY_DELAY_MS)
            for (parameter in parameters) {
                stopUnconfirmed = true
                try {
                    response(STOP_PREVIEW, command(STOP_PREVIEW, intArrayOf(parameter)))
                    finishPreview()
                    return
                } catch (e: PtpRefused) {
                    if (e.response != 0x2019 && e.response != 0xa001 && e.response != 0xa002) throw e
                }
            }
        }
        // Both stop forms were temporarily refused. Do not send another start while
        // a stop is in flight, but release the stale ownership so a later guarded
        // OpenCapture can prove the camera state by accepting or refusing a new start.
        previewTransaction = null
        stopUnconfirmed = false
        checkPreviewBeforeRelease = true
        trace(tr(R.string.ptp_trace_live_stop_unconfirmed))
    }

    private fun finishPreview(displaced: Boolean = false) {
        previewTransaction = null
        stopUnconfirmed = false
        checkPreviewBeforeRelease = false
        trace(tr(if (displaced) R.string.ptp_trace_live_displaced else R.string.ptp_trace_live_stopped))
    }

    private companion object {
        const val START_PREVIEW = 0x101c
        const val STOP_PREVIEW = 0x1018
        const val STOP_RETRY_DELAY_MS = 100L
    }

    private fun receive(op: Int, args: IntArray, maximum: Long, ahead: BulkReadAhead? = null, sink: Sink) {
        require(op in Op.readable)
        if (op == Op.PROP || op == Op.PROP_DESC) require(args.single() in Fuji.readable)
        val id = command(op, args)
        var received = 0L
        var declared = -1L
        try {
            val first = packet(wire.packet)
            if (first < 12) broken(tr(R.string.ptp_header_incomplete))
            val b = PtpData(buffer)
            val size = b.u32()
            val type = b.u16()
            if (type == 3) {
                response(op, id, first)
                if (op == Op.OBJECT) throw IntegrityError(tr(R.string.ptp_empty_object))
                return
            }
            if (type != 2 || b.u16() != op || b.i32() != id) broken(tr(R.string.ptp_data_mismatch))
            declared = size
            if (size < first || size - 12 > maximum || size == 0xffff_ffffL) broken(tr(R.string.ptp_data_too_large))
            // Drain even if the phone fills up so the next command starts on a container boundary.
            var failure: Exception? = null
            fun deliver(offset: Int, count: Int) {
                if (failure == null && count > 0) {
                    try { sink(buffer, offset, count) } catch (e: Exception) { failure = e }
                }
            }
            deliver(12, first - 12)
            received = first.toLong()
            if (ahead != null && size - 12 == maximum && failure == null) {
                ahead.read(size - received) { block ->
                    val n = block.remaining()
                    if (failure == null) try {
                        if (sink is BufferSink) sink.putBuffer(block) else {
                            block.get(buffer, 0, n)
                            sink(buffer, 0, n)
                        }
                    } catch (e: Exception) { failure = e }
                    received += n
                }
                if (!ahead.enabled) trace(tr(R.string.ptp_trace_prefetch_rejected))
            }
            var remaining = size - received
            while (remaining > 0) {
                val n = packet(minOf(buffer.size.toLong(), remaining).toInt())
                deliver(0, n)
                received += n
                remaining -= n
            }
            try { response(op, id) } catch (e: PtpRefused) {
                if (op == Op.OBJECT && size - 12 != maximum) throw IntegrityError(tr(R.string.ptp_object_length_mismatch))
                throw e
            }
            failure?.let { throw it }
            if (op == Op.OBJECT && size - 12 != maximum) throw IntegrityError(tr(R.string.ptp_object_length_mismatch))
        } catch (e: TransportLost) {
            poisoned = true
            trace(tr(R.string.ptp_trace_interrupted, op.hex(), received, declared.takeIf { it >= 0 }?.toString() ?: "?"))
            // An explicit size conflict on a volatile second read must not be
            // downgraded to a missing source just because the response was lost.
            if (op == Op.OBJECT && declared >= 0 && declared - 12 != maximum)
                throw IntegrityError(tr(R.string.ptp_object_length_interrupted))
            throw e
        }
    }

    private fun readPreference(code: Int) = PtpData(data(Op.PROP, code)).uint16Value()

    /** The only data-out path. The caller cannot supply a property or a value. */
    fun applyXt5Preferences(productId: Int, device: DeviceDataset, info: CameraInfo, active: () -> Boolean) {
        if (grant == null || !preferencesAvailable || !session || poisoned || previewTransaction != null)
            throw ModeError(tr(R.string.ptp_readonly_guard))
        // A timeout cannot prove the body ignored a command. Consume the whole grant before any I/O.
        preferencesAvailable = false
        if (productId != XT5_TETHER_PID || !info.isFuji || info.usbMode != 5 ||
            !info.model.trim().equals("X-T5", true) || !device.model.trim().equals("X-T5", true) ||
            !device.manufacturer.trim().equals("FUJIFILM", true) || Fuji.MODE !in device.properties ||
            Op.PROP !in device.operations || !active()) throw ModeError(tr(R.string.usb_cannot_verify_tether_session))

        // Validate all requested changes before writing either. Switch off SD recording last.
        val changes = mutableListOf<Triple<Int, Int, Int>>()
        fun prepare(code: Int, current: Int?, target: Int, allowed: Set<Int>) {
            if (code !in device.properties || current == null || current !in allowed)
                throw ModeError(tr(R.string.usb_cannot_confirm_property, code.hex()))
            trace("${code.hex()} · $current → $target")
            if (current == target) return
            if (!device.operations.containsAll(listOf(Op.PROP_DESC, Op.SET_PROP)) ||
                !PtpData(data(Op.PROP_DESC, code, limit = 256)).writableEnum(code, current, allowed))
                throw ModeError(tr(R.string.usb_property_not_compatible, code.hex()))
            changes.add(Triple(code, current, target))
        }
        if (grant.cameraPriority) prepare(Fuji.PRIORITY, info.priority, 1, setOf(1, 2))
        grant.recording.mediaRecord?.let { prepare(Fuji.MEDIA, info.mediaRecord, it, setOf(1, 2, 3, 4)) }

        for ((code, before, target) in changes) {
            if (PtpData(data(Op.PROP, Fuji.MODE)).scalar() != 5 || readPreference(code) != before || !active())
                throw ModeError(tr(R.string.usb_cannot_confirm_property, code.hex()))
            val id = command(Op.SET_PROP, intArrayOf(code))
            val payload = little(ByteArray(14)).putInt(14).putShort(2).putShort(Op.SET_PROP.toShort())
                .putInt(id).putShort(target.toShort()).array()
            send(payload)
            response(Op.SET_PROP, id)
            trace(if (code == Fuji.MEDIA) "0x1016 · ${tr(R.string.diag_media_record, target.toString())}"
                else tr(R.string.ptp_trace_property_requested, code.hex()))
            val actual = readPreference(code)
            if (code == Fuji.MEDIA) trace("0x1015 · ${tr(R.string.diag_media_record, actual?.toString() ?: "?")}")
            if (actual == null) throw ModeError(tr(R.string.usb_cannot_confirm_property, code.hex()))
            if (actual != target) throw ModeError(tr(R.string.usb_property_refused, code.hex()))
            if (code == Fuji.PRIORITY) trace(tr(R.string.usb_trace_property_readback, code.hex()))
        }
    }
}
