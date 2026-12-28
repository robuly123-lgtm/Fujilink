package studio.fujilink.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import studio.fujilink.core.*
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

internal interface CameraPort : Closeable {
    val info: CameraInfo
    val viewfinder: LiveSource? get() = null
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

/** Only the first PTP session can use these choices, even if the same cable stays connected. */
internal class Consent(
    val mirror: Boolean = false, val cameraPriority: Boolean = false, val monitor: Boolean = false,
    /** User allowed removing only the transient X-T5 live preview object after each frame. */
    val previewCleanup: Boolean = false,
) {
    private var claimed = false
    @Synchronized fun claim(): Consent? {
        if (claimed) return null
        claimed = true
        return this
    }
    fun verifyReopened(info: CameraInfo) {
        if ((mirror && info.mediaRecord != 1) || (cameraPriority && info.priority != 1))
            throw ModeError("重连后未确认原先请求的机身设置，请停拍并核对写卡状态")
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
    ?: if (vendorId == FUJI_VID) "FUJIFILM USB" else "USB 相机"

internal class AndroidWire(manager: UsbManager, device: UsbDevice) : Wire, BulkQueue, Closeable {
    private val intf = device.ptp() ?: throw ModeError("未发现 USB PTP 接口，请在相机上选择「USB 读卡器」或「USB TETHER 自动拍摄」")
    private fun endpoint(type: Int, direction: Int) =
        intf.endpoints().firstOrNull { it.type == type && it.direction == direction }
    private val input = endpoint(UsbConstants.USB_ENDPOINT_XFER_BULK, UsbConstants.USB_DIR_IN)
        ?: throw LinkError("未找到 USB 批量输入端点")
    private val output = endpoint(UsbConstants.USB_ENDPOINT_XFER_BULK, UsbConstants.USB_DIR_OUT)
        ?: throw LinkError("未找到 USB 批量输出端点")
    private val interrupt = endpoint(UsbConstants.USB_ENDPOINT_XFER_INT, UsbConstants.USB_DIR_IN)
    override val packet = input.maxPacketSize.also {
        if (it !in 16..1024) throw LinkError("不支持的 USB 包大小")
    }
    private val connection: UsbDeviceConnection = manager.openDevice(device) ?: throw TransportLost("无法打开 USB 设备")
    private val eventBuffer = ByteBuffer.allocateDirect(64)
    private var request: UsbRequest? = null
    private val completions = UsbCompletions<UsbRequest>()
    private val slots = arrayOfNulls<UsbRequest>(BulkReadAhead.DEPTH)
    override val readAhead by lazy(LazyThreadSafetyMode.NONE) { BulkReadAhead(this) }

    init {
        if (!connection.claimInterface(intf, true)) {
            connection.close()
            throw TransportLost("PTP 接口被占用，请退出系统导入器后重连")
        }
    }

    override fun send(data: ByteArray) {
        if (connection.bulkTransfer(output, data, data.size, 4_000) != data.size) {
            throw TransportLost("USB 批量写入命令超时")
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
        throw TransportLost("上次传输仍有残留，请保持连接，等待重新建立会话")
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
            if (left <= 0) throw TransportLost("USB 预读超时")
            val done = connection.requestWait(left) ?: throw TransportLost("USB 预读请求失效")
            completions.complete(done)?.let { return it }
        }
    }

    fun event(waitMs: Long): CameraEvent? {
        val ep: UsbEndpoint = interrupt ?: return null
        val current = request ?: UsbRequest().also {
            if (!it.initialize(connection, ep)) { it.close(); throw LinkError("USB 中断端点不可用") }
            request = it
        }
        if (completions.needsEvent) {
            eventBuffer.clear()
            if (!current.queue(eventBuffer)) throw LinkError("无法排队 USB 事件")
            completions.queuedEvent(current)
        }
        if (!completions.eventReady) {
            val done = try { connection.requestWait(waitMs) } catch (_: TimeoutException) { return null }
            if (done !== current) throw LinkError("USB 事件请求异常")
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

internal class NeedsTether : LinkError("相机可能已处于联机模式。请确认写卡风险或切换至 USB 读卡器")

internal fun validateMode(info: CameraInfo, mode: Mode) {
    if (info.usbMode == 6 || info.usbMode == 8)
        throw ModeError("相机处于 RAW 转换或网络相机模式，请检查相机「连接模式」")
    if (mode == Mode.READER && info.looksTethered()) throw NeedsTether()
    if (mode == Mode.TETHER && info.isFuji && !info.looksTethered())
        throw ModeError("未确认富士联机模式。请先在机身选择 USB TETHER 自动拍摄，再重新连接", Mode.READER)
    if (mode == Mode.TETHER && !info.isFuji && 0x100e !in info.operations && 0x101c !in info.operations)
        throw ModeError("此设备未报告联机拍摄能力，请尝试读卡导入", Mode.READER)
    if (info.readableStores().isEmpty()) throw ModeError("没有可读取的照片存储区，请检查 SD 卡和 USB 模式")
}

internal fun openCamera(
    manager: UsbManager, device: UsbDevice, options: Options, consent: Consent?,
    trace: (String) -> Unit, firstConnection: Boolean = true,
): CameraPort {
    if (!manager.hasPermission(device)) throw LinkError("USB 访问权限已失效")
    if (device.ptp() == null) throw ModeError("没有可用的 PTP/MTP 接口，检查相机 USB 连接模式")
    if (options.mode == Mode.TETHER && consent == null) throw NeedsTether()
    val fuji = device.vendorId == FUJI_VID
    if (!fuji && consent != null && (consent.cameraPriority || consent.mirror))
        throw ModeError("可选写卡和机身优先请求仅支持已经核实的 X-T5")
    // MtpDevice.open() sends OpenSession itself. Probe Fuji capabilities without opening
    // a session first, so a tether PID cannot silently slip through the reader workflow.
    if (options.mode == Mode.READER && fuji) {
        val probe = runCatching {
            AndroidWire(manager, device).use { bus ->
                PtpData(PtpPipe(bus, trace = trace).data(Op.DEVICE)).device()
            }
        }.getOrNull()
        trace("无会话 GetDeviceInfo · ${if (probe == null) "不可用" else "已读取"}")
        if (probe?.likelyTether() == true ||
            (probe == null && device.productId == XT5_TETHER_PID)) throw NeedsTether()
    }
    if (!options.forcePtp && !(fuji && options.mode == Mode.TETHER)) {
        try {
            return MtpPort.open(manager, device, options.mode, trace)
        } catch (e: Exception) {
            if (e is NeedsTether || e is ModeError || e is SecurityException) throw e
            trace("Android MTP 不可用 · 尝试 USB PTP：${e.publicReason()}")
        }
    }
    return DirectPort.open(manager, device, options.mode, consent, trace, firstConnection && !options.forcePtp)
}
