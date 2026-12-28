package studio.fujilink.usb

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
    private val wire: Wire, consent: Consent? = null, private val trace: (String) -> Unit,
) {
    private val grant = consent?.claim()
    private val writable = mutableSetOf<Int>().apply {
        if (grant?.mirror == true) add(Fuji.MEDIA)
        if (grant?.cameraPriority == true) add(Fuji.PRIORITY)
    }
    private val allowMonitor = consent?.monitor == true
    private var allowPreviewCleanup = grant?.previewCleanup == true && allowMonitor
    private var previewTransaction: Int? = null
    private var stopUnconfirmed = false
    // 16 KiB worked on the tested X-T5 / Android combination; larger reads failed there.
    private val buffer = ByteArray(BULK_BYTES)
    private var transaction = 1
    private var session = false
    private var poisoned = false
    val interrupted get() = poisoned

    private fun command(op: Int, args: IntArray): Int {
        if (poisoned) throw TransportLost("PTP 会话已中断")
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
            throw TransportLost("USB 批量写入中断", e)
        }
    }

    private fun packet(max: Int): Int {
        repeat(3) {
            val n = try { wire.receive(buffer, max) } catch (e: Exception) {
                poisoned = true
                throw TransportLost("USB 批量读取中断", e)
            }
            if (n < 0 || n > max) broken("USB 批量读取失败")
            if (n > 0) return n
        }
        broken("USB 返回连续空包")
    }

    private fun broken(reason: String): Nothing {
        poisoned = true
        throw TransportLost(reason)
    }

    private fun response(op: Int, id: Int, n: Int = packet(wire.packet)) {
        if (n !in 12..32) {
            trace("响应长度异常 · ${op.hex()} 收到 $n 字节")
            broken("PTP 响应长度异常")
        }
        val b = PtpData(buffer)
        if (b.i32() != n || b.u16() != 3) broken("PTP 响应类型异常")
        val code = b.u16()
        if (b.i32() != id) broken("PTP 响应序号不一致")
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
            trace("OpenSession 返回会话占用 · 尝试关闭残留会话")
            try { response(Op.CLOSE, command(Op.CLOSE, intArrayOf())) }
            catch (e2: PtpRefused) { trace("残留会话关闭未确认 · ${e2.response.hex()}") }
            response(Op.OPEN, command(Op.OPEN, intArrayOf(1)))
        }
        session = true
        trace("OpenSession 0x1002 · OK")
    }

    fun close(): Boolean {
        writable.clear()
        allowPreviewCleanup = false
        if (!session) return !poisoned
        if (!poisoned) runCatching { stopPreview() }
        val closed = !poisoned && runCatching { response(Op.CLOSE, command(Op.CLOSE, intArrayOf())) }.isSuccess
        session = false
        trace(if (closed) "CloseSession 0x1003 · OK" else "机身未确认关闭 PTP 会话")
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
        trace(if (ahead == null) "GetObject 0x1009" else "GetObject 0x1009 · 源复读预读 4 × 16 KiB")
        receive(Op.OBJECT, intArrayOf(handle), expected, ahead, sink)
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
        if (!cleanup) trace("X-T5 · 只读取景，不清理预览对象")
        return object : LiveSource {
            private var previousReleased = false
            override var newObjectPerRead = false
                private set
            override fun read(): ByteArray? {
                val camera = current()
                if (stopUnconfirmed || camera.identity != info.identity || !camera.isFuji || camera.usbMode != 5 ||
                    camera.stores.none { it.live && it.id == FUJI_LIVE })
                    throw LinkError("机身取景状态已变化，请检查连接")
                if (previewTransaction == null) {
                    previousReleased = false
                    val id = command(START_PREVIEW, intArrayOf(0, 0))
                    try { response(START_PREVIEW, id) } catch (e: PtpRefused) {
                        if (e.response == 0xa002)
                            throw LinkError("机身拒绝开启取景：请退出相机菜单或回放、轻按机身快门返回拍摄界面后重试")
                        throw e
                    }
                    previewTransaction = id
                    trace("X-T5 · 已请求实时取景")
                }
                return try {
                    val infoData = PtpData(data(Op.INFO, FUJI_LIVE_HANDLE, limit = 16 * 1024))
                    if (infoData.i32() != FUJI_LIVE)
                        throw LinkError("取景对象不在机身预览区，已停止取景")
                    val format = infoData.u16()
                    val protection = infoData.u16()
                    if (format != 0x3801 && format != 0x3808 && format != 0x3800 && format != 0x3000)
                        throw LinkError("取景对象格式异常，已停止取景")
                    val size = infoData.u32()
                    if (size == 0L) return null
                    if (size !in 4L..MAX_THUMB.toLong()) throw LinkError("机身取景帧大小异常")
                    val jpeg = ByteArray(size.toInt())
                    var offset = 0
                    receive(Op.OBJECT, intArrayOf(FUJI_LIVE_HANDLE), size) { bytes, start, count ->
                        bytes.copyInto(jpeg, offset, start, start + count)
                        offset += count
                    }
                    if (!validPreview(jpeg))
                        throw LinkError("相机没有返回完整的 JPEG 取景帧")
                    newObjectPerRead = previousReleased
                    previousReleased = cleanup && allowPreviewCleanup && protection == 0 &&
                        (format == 0x3801 || format == 0x3808) && cleanupPreview()
                    jpeg
                } catch (e: PtpRefused) {
                    if (e.response in listOf(0x2008, 0x2019, 0x200f)) null else throw e
                }
            }
            override fun stop() = stopPreview()
        }
    }

    private fun cleanupPreview(): Boolean {
        // Authorized by the per-connection consent: remove only the transient live
        // preview object (0x80000001 in the Live store) right after its JPEG was
        // validated. Photo objects, card contents and still-store RAM copies are never
        // targeted; no other code path can issue DeleteObject.
        check(allowPreviewCleanup && previewTransaction != null && !stopUnconfirmed)
        val id = command(Op.DELETE, intArrayOf(FUJI_LIVE_HANDLE, 0))
        try {
            response(Op.DELETE, id)
            return true
        } catch (e: PtpRefused) {
            allowPreviewCleanup = false
            trace("取景临时预览清理被机身拒绝 · ${e.response.hex()} · 本次会话改为只读")
            return false
        }
    }

    private fun stopPreview() {
        val id = previewTransaction ?: return
        previewTransaction = null
        if (!poisoned) {
            stopUnconfirmed = true
            response(STOP_PREVIEW, command(STOP_PREVIEW, intArrayOf(id)))
            stopUnconfirmed = false
            trace("X-T5 · 已结束实时取景")
        }
    }

    private companion object {
        const val START_PREVIEW = 0x101c
        const val STOP_PREVIEW = 0x1018
    }

    private fun receive(op: Int, args: IntArray, maximum: Long, ahead: BulkReadAhead? = null, sink: Sink) {
        require(op in Op.readable)
        if (op == Op.PROP || op == Op.PROP_DESC) require(args.single() in Fuji.readable)
        val id = command(op, args)
        var received = 0L
        var declared = -1L
        try {
            val first = packet(wire.packet)
            if (first < 12) broken("PTP 数据头不完整")
            val b = PtpData(buffer)
            val size = b.u32()
            val type = b.u16()
            if (type == 3) {
                response(op, id, first)
                if (op == Op.OBJECT) throw IntegrityError("相机返回空对象")
                return
            }
            if (type != 2 || b.u16() != op || b.i32() != id) broken("PTP 数据与请求不符")
            declared = size
            if (size < first || size - 12 > maximum || size == 0xffff_ffffL) broken("PTP 数据大小超出预期")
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
                if (!ahead.enabled) trace("USB 预读排队被拒，本次会话改用同步读取")
            }
            var remaining = size - received
            while (remaining > 0) {
                val n = packet(minOf(buffer.size.toLong(), remaining).toInt())
                deliver(0, n)
                received += n
                remaining -= n
            }
            try { response(op, id) } catch (e: PtpRefused) {
                if (op == Op.OBJECT && size - 12 != maximum) throw IntegrityError("PTP 对象长度不符")
                throw e
            }
            failure?.let { throw it }
            if (op == Op.OBJECT && size - 12 != maximum) throw IntegrityError("PTP 对象长度不符")
        } catch (e: TransportLost) {
            poisoned = true
            trace("${op.hex()} 传输中断 · 已收 $received / ${if (declared >= 0) declared.toString() else "?"} 字节")
            // An explicit size conflict on a volatile second read must not be
            // downgraded to a missing source just because the response was lost.
            if (op == Op.OBJECT && declared >= 0 && declared - 12 != maximum)
                throw IntegrityError("PTP 对象长度不符，会话已中断")
            throw e
        }
    }

    /** The sole data-out path. No arbitrary commands, filenames, values or uploads. */
    fun requestCameraPreference(property: Int) {
        require(property == Fuji.MEDIA || property == Fuji.PRIORITY)
        // Consume before sending: a timeout cannot prove the camera ignored the request.
        if (!writable.remove(property)) throw ModeError("只读保护：未修改机身设置，请重新连接并确认")
        val id = command(Op.SET_PROP, intArrayOf(property))
        val payload = little(ByteArray(14)).putInt(14).putShort(2).putShort(Op.SET_PROP.toShort())
            .putInt(id).putShort(1).array()
        send(payload)
        response(Op.SET_PROP, id)
        trace("用户授权 ${property.hex()} → 1 · 等待读回")
    }
}
