package studio.fujilink.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import studio.fujilink.R
import studio.fujilink.core.*

internal class Diagnostics {
    enum class Area { LIVE, STILL }
    private val lines = ArrayDeque<String>()
    private val captured = mutableSetOf<Area>()
    private val problems = ArrayDeque<List<String>>()
    private val events = MutableStateFlow<List<String>>(emptyList())
    val log = events.asStateFlow()
    private val hardware = MutableStateFlow(tr(R.string.diag_no_camera))
    val usb = hardware.asStateFlow()
    private var publicHardware = tr(R.string.diag_no_device)
    private var repeat = 0
    private var previous = ""

    @Synchronized fun beginConnection() {
        captured.clear()
    }

    // Preserve the protocol replies leading up to the first interruption in
    // each subsystem, even after a later burst or reconnect rolls the log.
    @Synchronized fun firstProblem(area: Area, reason: String) {
        if (!captured.add(area)) return
        val time = displayDate(System.currentTimeMillis(), "HH:mm:ss")
        problems.addLast(lines.takeLast(12) + "$time  $area · $reason")
        if (problems.size > 4) problems.removeFirst()
    }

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
        // Avoid copying the full export history into the UI on every event.
        if (lines.size > 1600) lines.removeFirst()
        events.value = lines.takeLast(480).asReversed()
    }

    fun inspect(device: UsbDevice, granted: Boolean) {
        publicHardware = buildString {
            appendLine("VID ${device.vendorId.hex()}   PID ${device.productId.hex()}")
            appendLine(tr(R.string.diag_usb_permission, tr(if (granted) R.string.diag_granted else R.string.diag_denied)))
            device.interfaces().forEach { i ->
                appendLine(tr(R.string.diag_interface, i.id, i.interfaceClass, i.interfaceSubclass, i.interfaceProtocol))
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
            append(tr(R.string.diag_no_capabilities))
            return@buildString
        }
        appendLine(camera.protocol)
        if (!export) appendLine("${camera.model}  ${camera.version}")
        appendLine(tr(R.string.diag_operations, camera.operations.size))
        appendLine(camera.operations.joinToString(" ") { it.hex() }.ifEmpty { tr(R.string.diag_not_reported) })
        appendLine(tr(R.string.diag_events, camera.events.size))
        appendLine(camera.events.joinToString(" ") { it.hex() }.ifEmpty { tr(R.string.diag_not_reported) })
        appendLine(tr(R.string.diag_stores, camera.stores.size))
        camera.stores.forEachIndexed { i, s ->
            val title = when {
                s.live -> tr(R.string.diag_store_live)
                s.volatile -> tr(R.string.diag_store_volatile)
                export -> tr(R.string.gallery_store, i + 1)
                else -> s.name.ifBlank { tr(R.string.gallery_store, i + 1) }
            }
            appendLine("${s.id.hex(8)} $title")
            if (s.id == FUJI_STILLS) appendLine(tr(if (s.confirmedStillRam)
                R.string.diag_still_confirmed else R.string.diag_still_unknown))
            if (!export) appendLine(tr(R.string.diag_store_free, s.free?.toString() ?: "—", s.capacity?.toString() ?: "—"))
        }
        if (camera.isFuji) {
            appendLine(tr(R.string.diag_usb_mode, camera.usbMode?.toString() ?: "—"))
            appendLine(tr(R.string.diag_media_record, camera.mediaRecord?.toString() ?: "—"))
            appendLine(tr(R.string.diag_priority, camera.priority?.toString() ?: "—"))
            if (camera.releasedFiles > 0) appendLine(tr(R.string.still_released_count, camera.releasedFiles,
                camera.bufferFree?.toString() ?: "—"))
            append(tr(R.string.diag_buffer, camera.bufferFree?.toString() ?: "—"))
        }
    }.trim()

    @Synchronized fun export(state: LinkState): String = buildString {
        appendLine("Fujilink 1.5.1 · Android API ${Build.VERSION.SDK_INT}")
        if (state.sessionMode == Mode.TETHER) {
            appendLine(tr(if (state.photosOnly) R.string.mode_instant else R.string.mode_live))
            appendLine(tr(if (state.camera?.releaseStills == true) R.string.trace_still_enabled else R.string.trace_still_disabled))
        }
        appendLine(publicHardware)
        appendLine(tr(R.string.diag_state, state.phase.name))
        appendLine(capability(state.camera, true))
        appendLine("USB / PTP")
        // No user-controlled text, system paths, USB serials, storage labels, filenames,
        // EXIF, URIs or content hashes are sent to note().
        for (problem in problems) {
            if (problem.size > 1 && lines.any { it === problem.first() }) continue
            appendLine(problem.joinToString("\n"))
            appendLine("…")
        }
        appendLine(lines.joinToString("\n"))
    }
}
