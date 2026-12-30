package studio.fujilink.usb

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import studio.fujilink.Fujilink
import studio.fujilink.R
import studio.fujilink.core.*
import studio.fujilink.data.Photo
import studio.fujilink.transfer.LinkService

class GrantReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as Fujilink).hub.permissionResult(intent)
    }
}

internal data class ThumbRequest(val photo: RemotePhoto, val answer: CompletableDeferred<ByteArray?>)
internal data class ReceivedPhoto(val photo: Photo, val at: Long)
internal sealed interface Command {
    data class Import(val keys: Set<String>) : Command
    data class Retry(val key: String) : Command
    data class Dismiss(val key: String, val enqueued: Long) : Command
    data object Rescan : Command
}

internal open class SessionQueue(
    val deviceName: String, val mode: Mode, val monitorRequested: Boolean = false,
    val releaseRequested: Boolean = false,
    val recording: RecordingTarget = RecordingTarget.UNCHANGED,
) {
    // Keep the same launch across transport retries, even if the USB name is reused.
    val monitorSession = if (mode == Mode.TETHER) System.nanoTime() else null
    val photosOnly = mode == Mode.TETHER && !monitorRequested
    // Only handles awaiting classification survive a transport reopen, never a new connection.
    val pendingCaptures = mutableSetOf<Int>()
    var pendingCamera: String? = null
    // Keep transfer rules on a same-body retry. Release permission stays on the original port.
    var verifiedCamera: String? = null
    val commands = Channel<Command>(Channel.UNLIMITED)
    val thumbs = Channel<ThumbRequest>(64)
    @Volatile var closed = false
    var failedLiveAttempt: Int? = null
    private var hintsEnabled = mode == Mode.TETHER

    // Survive a transport reopen. A failed optional query must not trigger a reconnect loop.
    fun checkBufferChange(read: () -> Boolean): Boolean {
        if (!hintsEnabled) return false
        return try { read() } catch (e: TransportLost) {
            hintsEnabled = false
            throw TransportLost(tr(R.string.usb_hint_read_interrupted), e)
        }
    }

    fun close() {
        closed = true
        commands.close()
        thumbs.close()
        while (true) (thumbs.tryReceive().getOrNull() ?: break).answer.complete(null)
    }
}

internal class Connection(val usb: UsbDevice, mode: Mode, val consent: Consent?) :
    SessionQueue(usb.deviceName, mode, consent?.monitor == true, consent?.releaseStills == true,
        consent?.recording ?: RecordingTarget.UNCHANGED) {
    var detachedReason: String? = null
}

/** The user grant is held only in memory and is tied to the current enumeration. */
internal class LinkHub(private val app: Fujilink) {
    val manager: UsbManager = app.getSystemService(UsbManager::class.java)
    val state = MutableStateFlow(LinkState())
    val choosingMode = MutableStateFlow(true)
    val remote = MutableStateFlow<List<RemotePhoto>>(emptyList())
    val known = MutableStateFlow<Set<String>>(emptySet())
    val progress = MutableStateFlow<Progress?>(null)
    val paused = MutableStateFlow(false)
    val showLatest = MutableStateFlow<String?>(null)
    val live = MutableStateFlow(LiveFeed())
    val received = MutableStateFlow<ReceivedPhoto?>(null)
    val monitoring = MutableStateFlow(false)
    val previewAttempt = MutableStateFlow(0)
    val notice = MutableStateFlow<String?>(null)
    val sessionLock = Mutex()
    internal val diagnostic get() = app.diagnostic
    private var awaiting: UsbDevice? = null
    private var dismissed: String? = null
    private var pendingAction: String? = null
    private val serviceIntent get() = Intent(app, LinkService::class.java)
    private var nonce = 0
    @Volatile var active: Connection? = null
        private set

    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val usb = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                ?: return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (usb.deviceName == active?.usb?.deviceName || usb.deviceName == awaiting?.deviceName ||
                        usb.deviceName == state.value.usbName) {
                        diagnostic.note(tr(R.string.usb_diag_detached))
                        stop(tr(R.string.usb_detached_keep_queue))
                    }
                    if (usb.deviceName == dismissed) dismissed = null
                }
                // A fresh physical attach supersedes any previous denial/dismissal,
                // including a role change back from charging-only mode.
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (usb.candidate()) discover(explicit = true)
            }
        }
    }

    fun register() {
        ContextCompat.registerReceiver(app, changes, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun attached(d: UsbDevice): Boolean = manager.deviceList[d.deviceName]?.let {
        it.deviceId == d.deviceId && it.vendorId == d.vendorId && it.productId == d.productId
    } == true

    fun offerModes() {
        if (active == null && pendingAction == null && state.value.phase in listOf(Phase.IDLE, Phase.ERROR))
            choosingMode.value = true
    }

    fun chooseMode(mode: Mode, useViewfinder: Boolean) {
        if (!choosingMode.value || active != null || pendingAction != null || state.value.phase == Phase.CONFIRM) return
        app.prefs.edit { it.copy(mode = mode, useViewfinder = if (mode == Mode.TETHER) useViewfinder else it.useViewfinder) }
        state.value = LinkState()
        choosingMode.value = false
        if (manager.deviceList.values.any { it.candidate() }) discover(explicit = true)
    }

    fun discover(explicit: Boolean = false) {
        if (choosingMode.value) return
        val previous = active?.usb ?: awaiting
        if (previous != null && !attached(previous)) {
            stop(tr(R.string.usb_detached_check_cable))
            dismissed = null
        }
        if (active != null || pendingAction != null || state.value.phase == Phase.CONFIRM) return
        val list = manager.deviceList.values.filter { it.candidate() }
        val d = list.maxByOrNull {
            when {
                it.vendorId == FUJI_VID && it.productId == XT5_TETHER_PID -> 3
                it.vendorId == FUJI_VID -> 2
                else -> 1
            }
        }
        if (d == null) {
            if (explicit) {
                diagnostic.note(tr(R.string.usb_diag_no_ptp_device))
                state.value = LinkState(message = tr(if (app.packageManager.hasSystemFeature(
                        android.content.pm.PackageManager.FEATURE_USB_HOST))
                    R.string.usb_no_camera_detected else R.string.usb_no_host_support))
            }
            return
        }
        if (dismissed == d.deviceName && !explicit) return
        dismissed = null
        awaiting = d
        diagnostic.inspect(d, manager.hasPermission(d))
        if (d.vendorId == FUJI_VID && d.ptp() == null) {
            val reason = tr(if (d.interfaces().any { it.interfaceClass == android.hardware.usb.UsbConstants.USB_CLASS_VIDEO })
                R.string.usb_video_interface_detected else R.string.usb_no_ptp_for_xt5)
            denied(d, reason)
            return
        }
        diagnostic.note(tr(R.string.usb_diag_attached, d.vendorId.hex(), d.productId.hex()))
        if (manager.hasPermission(d)) return authorized(d)
        state.value = LinkState(Phase.PERMISSION, d.deviceName, message = tr(R.string.usb_waiting_permission))
        val action = "${app.packageName}.USB_PERMISSION.${++nonce}"
        pendingAction = action
        val intent = Intent(app, GrantReceiver::class.java).setAction(action)
        val flag = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val token = PendingIntent.getBroadcast(app, nonce, intent, PendingIntent.FLAG_ONE_SHOT or flag)
        try { manager.requestPermission(d, token) } catch (e: Exception) {
            pendingAction = null
            denied(d, e.publicReason())
        }
    }

    fun permissionResult(intent: Intent) {
        val d = awaiting ?: return
        if (pendingAction == null || intent.action != pendingAction) return
        pendingAction = null
        val reported = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        if (!attached(d)) return stop(tr(R.string.usb_replug_cable))
        if (reported?.deviceName == d.deviceName && manager.hasPermission(d) &&
            intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) authorized(d)
        else denied(d, tr(R.string.usb_permission_denied_retry))
    }

    private fun denied(d: UsbDevice, reason: String) {
        dismissed = d.deviceName
        diagnostic.note(reason)
        state.value = LinkState(Phase.ERROR, d.deviceName, message = reason)
    }

    private fun authorized(device: UsbDevice) {
        diagnostic.inspect(device, true)
        if (app.prefs.state.value.mode == Mode.TETHER ||
            (device.vendorId == FUJI_VID && device.productId == XT5_TETHER_PID)) {
            requestConfirmation(device, tr(R.string.usb_confirm_write_risk))
        } else start(device, null)
    }

    private fun requestConfirmation(device: UsbDevice, message: String) {
        val xt5 = device.vendorId == FUJI_VID && device.productId == XT5_TETHER_PID
        state.value = LinkState(Phase.CONFIRM, device.deviceName, message = message,
            xt5Confirmation = if (xt5) ++nonce else null)
    }

    fun confirm(prompt: LinkState, consent: Consent) {
        val d = awaiting ?: return
        if (state.value !== prompt || prompt.phase != Phase.CONFIRM || prompt.usbName != d.deviceName) return
        if (consent.releaseStills || consent.requestsSettings || consent.previewCleanup) {
            if (prompt.xt5Confirmation == null || d.vendorId != FUJI_VID || d.productId != XT5_TETHER_PID) return
        }
        if ((consent.releaseStills || consent.recording != RecordingTarget.UNCHANGED) && paused.value) return
        if (!attached(d)) return stop(tr(R.string.usb_replug_cable))
        if (!manager.hasPermission(d)) return denied(d, tr(R.string.usb_permission_expired_reauthorize))
        app.prefs.edit { it.copy(mode = Mode.TETHER) }
        start(d, consent)
    }

    private fun start(device: UsbDevice, consent: Consent?) {
        val mode = app.prefs.state.value.mode
        if (mode == Mode.TETHER && consent == null) return
        diagnostic.beginConnection()
        active = Connection(device, mode, consent)
        state.value = LinkState(Phase.OPENING, device.deviceName, message = tr(R.string.usb_opening_session),
            sessionMode = mode, photosOnly = active?.photosOnly == true)
        try {
            ContextCompat.startForegroundService(app, serviceIntent)
        } catch (_: Exception) {
            active?.close()
            active = null
            denied(device, tr(R.string.usb_background_blocked))
        }
    }

    fun changeMode(mode: Mode) {
        if (app.prefs.state.value.mode == mode) return
        if (active != null || state.value.busy) {
            notice.value = tr(R.string.usb_disconnect_before_switch)
            return
        }
        app.prefs.edit { it.copy(mode = mode) }
        if (manager.deviceList.values.any { it.candidate() }) discover(true)
    }

    fun stop(reason: String? = null) {
        dismissed = awaiting?.deviceName ?: active?.usb?.deviceName
        pendingAction = null
        awaiting = null
        val connection = active
        if (connection != null) {
            // Stop admitting work. LinkService retains the session and wake lock until
            // the current file and CameraPort.use { ... } have both finished.
            if (reason != null) connection.detachedReason = reason
            connection.close()
            live.value = LiveFeed()
            state.update { it.copy(phase = Phase.CLOSING, message = reason ?: tr(R.string.usb_closing_do_not_unplug)) }
            return
        }
        app.stopService(serviceIntent)
        clear()
        state.value = LinkState(message = reason ?: tr(R.string.usb_connection_stopped))
    }

    fun ended(connection: Connection, cause: Throwable?) {
        if (active !== connection) return
        val requested = connection.closed
        connection.close()
        active = null
        clear()
        val detached = connection.detachedReason
        if (detached != null) {
            state.value = LinkState(message = detached)
            if (manager.deviceList.values.any { it.candidate() && it.deviceName != dismissed }) discover()
        } else if (requested && cause == null) {
            diagnostic.note(tr(R.string.usb_diag_released))
            state.value = LinkState(message = tr(R.string.usb_session_closed_message))
        } else if (cause is NeedsTether && !requested) {
            awaiting = connection.usb
            requestConfirmation(connection.usb, cause.detail)
        } else if (cause != null) {
            dismissed = connection.usb.deviceName
            val detail = cause.publicReason()
            val message = if (cause is TransportLost) tr(R.string.usb_extra_connect_advice, detail) else detail
            state.value = state.value.copy(phase = Phase.ERROR, message = message, reason = null,
                suggestedMode = (cause as? ModeError)?.suggestion, transferIssue = null)
        } else state.value = LinkState()
    }

    private fun clear() {
        remote.value = emptyList()
        known.value = emptySet()
        progress.value = null
        live.value = LiveFeed()
        received.value = null
        showLatest.value = null
    }

    fun send(command: Command) {
        if (active?.commands?.trySend(command)?.isSuccess != true) notice.value = tr(R.string.usb_connect_camera_first)
    }

    suspend fun thumb(photo: RemotePhoto): ByteArray? {
        val session = active ?: return null
        if (photo.thumbBytes !in 1..MAX_THUMB.toLong()) return null
        val reply = CompletableDeferred<ByteArray?>()
        if (session.thumbs.trySend(ThumbRequest(photo, reply)).isFailure) return null
        return try { withTimeoutOrNull(30_000) { reply.await() } } finally { reply.cancel() }
    }

    fun togglePause() = paused.update { !it }
}
