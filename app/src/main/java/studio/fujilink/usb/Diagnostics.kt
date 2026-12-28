package studio.fujilink.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import studio.fujilink.core.*

internal class Diagnostics {
    private val lines = ArrayDeque<String>()
    private val events = MutableStateFlow<List<String>>(emptyList())
    val log = events.asStateFlow()
    private val hardware = MutableStateFlow("未发现 USB 相机")
    val usb = hardware.asStateFlow()
    private var publicHardware = "无设备"
    private var repeat = 0
    private var previous = ""

    @Synchronized fun note(event: String) {
        if (previous == event && lines.isNotEmpty()) {
            ++repeat
            lines.removeLast()
        } else {
            previous = event
            repeat = 1
        }
        val time = displayDate(System.currentTimeMillis(), "HH:mm:ss")
        lines.addLast("$time  $event" + if (repeat > 1) " ×$repeat" else "")
        if (lines.size > 160) lines.removeFirst()
        events.value = lines.reversed()
    }

    fun inspect(device: UsbDevice, granted: Boolean) {
        publicHardware = buildString {
            appendLine("VID ${device.vendorId.hex()}   PID ${device.productId.hex()}")
            appendLine("USB 授权：${if (granted) "已授权" else "未授权"}")
            device.interfaces().forEach { i ->
                appendLine("接口 ${i.id} · ${i.interfaceClass}/${i.interfaceSubclass}/${i.interfaceProtocol}")
                for (ep in i.endpoints()) {
                    val direction = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                    val type = when (ep.type) {
                        2 -> "Bulk"
                        3 -> "Interrupt"
                        1 -> "Isochronous"
                        else -> "Control"
                    }
                    appendLine("  ${ep.address.hex(2)}   $type $direction · ${ep.maxPacketSize} B")
                }
            }
        }.trimEnd()
        hardware.value = "${device.safeName()}\n${device.deviceName}\n$publicHardware"
    }

    fun capability(camera: CameraInfo?, export: Boolean = false): String = buildString {
        if (camera == null) {
            append("尚未读取相机能力")
            return@buildString
        }
        appendLine(camera.protocol)
        if (!export) appendLine("${camera.model}  ${camera.version}")
        appendLine("操作 · ${camera.operations.size}")
        appendLine(camera.operations.joinToString(" ") { it.hex() }.ifEmpty { "未报告" })
        appendLine("事件 · ${camera.events.size}")
        appendLine(camera.events.joinToString(" ") { it.hex() }.ifEmpty { "未报告" })
        appendLine("存储区 · ${camera.stores.size}")
        camera.stores.forEachIndexed { i, s ->
            val title = when {
                s.live -> "取景（不导入）"
                s.volatile -> "临时缓存"
                export -> "存储区 ${i + 1}"
                else -> s.name.ifBlank { "存储区 ${i + 1}" }
            }
            appendLine("${s.id.hex(8)} $title")
            if (!export) appendLine("剩余 ${s.free ?: "—"} / 容量 ${s.capacity ?: "—"} B")
        }
        if (camera.isFuji) {
            appendLine("USB 模式 D16E：${camera.usbMode ?: "—"}")
            appendLine("记录目标 D20C：${camera.mediaRecord ?: "—"}")
            appendLine("控制优先 D207：${camera.priority ?: "—"}")
            append("可用缓存 D20E：${camera.bufferFree ?: "—"}")
        }
    }.trim()

    fun export(state: LinkState): String = buildString {
        appendLine("Fujilink · Android API ${Build.VERSION.SDK_INT}")
        appendLine(publicHardware)
        appendLine("状态：${state.phase.name}")
        appendLine(capability(state.camera, true))
        appendLine("USB / PTP")
        // No user-controlled text, system paths, USB serials, storage labels, filenames,
        // EXIF, URIs or content hashes are sent to note().
        appendLine(events.value.asReversed().joinToString("\n"))
    }
}
