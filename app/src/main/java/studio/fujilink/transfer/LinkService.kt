package studio.fujilink.transfer

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import studio.fujilink.Fujilink
import studio.fujilink.MainActivity
import studio.fujilink.R
import studio.fujilink.core.*
import studio.fujilink.usb.*

class LinkService : Service() {
    private val app get() = application as Fujilink
    private val hub get() = app.hub
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var worker: Job? = null
    private var notifications: Job? = null
    private lateinit var wake: PowerManager.WakeLock
    private var renewed = 0L
    private var notified = 0L

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fujilink:USB")
            .apply { setReferenceCounted(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "相机传输", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            hub.stop()
            return START_NOT_STICKY
        }
        if (intent?.action == PAUSE) {
            hub.togglePause()
            return START_NOT_STICKY
        }
        val session = hub.active
        if (session == null || !hub.manager.hasPermission(session.usb)) {
            if (session != null) hub.ended(session, LinkError("USB 授权已丢失"))
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, notification("正在连接相机", null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: SecurityException) {
            hub.ended(session, e)
            stopSelf()
            return START_NOT_STICKY
        }
        worker?.cancel()
        notifications?.cancel()
        notifications = scope.launch {
            combine(hub.state, hub.progress, hub.paused) { link, p, paused ->
                val title = when {
                    link.phase == Phase.CLOSING -> link.message
                    paused -> "队列已暂停"
                    p != null -> p.stage.title
                    else -> link.message.ifBlank { "USB 已连接" }
                }
                title to p
            }.collect { (title, p) -> notifyStatus(title, p) }
        }
        worker = scope.launch {
            var failure: Throwable? = null
            try {
                withContext(Dispatchers.IO) { hub.sessionLock.withLock { runConnection(session) } }
            } catch (e: CancellationException) {
                failure = LinkError("会话异常中断，请核对机身状态和原图")
                throw e
            } catch (e: Exception) {
                failure = e
                app.diagnostic.note(e.publicReason())
            } finally {
                if (hub.active === session) {
                    hub.ended(session, failure)
                    if (hub.active == null) stopSelf()
                }
                keepAwake(false)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runConnection(session: Connection) {
        app.recovery.await()
        val runtime = TransferRuntime(hub, app.dao, app.store, app.prefs.state, app.diagnostic::note)
        var failures = 0
        while (currentCoroutineContext().isActive && !session.closed) {
            val started = SystemClock.elapsedRealtime()
            try {
                keepAwake(true)
                val options = app.prefs.state.value.copy(mode = session.mode)
                val grant = if (failures == 0) session.consent else session.consent?.let { Consent(monitor = it.monitor) }
                openCamera(hub.manager, session.usb, options, grant, app.diagnostic::note, failures == 0).use { port ->
                    if (failures > 0) session.consent?.verifyReopened(port.info)
                    try {
                        if (!session.closed) TransferEngine(runtime, session, port, ::keepAwake, ::vibrate).run()
                    } catch (e: CancellationException) {
                        // A voluntary stop should leave use() normally so close errors are reported.
                        if (!session.closed || !currentCoroutineContext().isActive) throw e
                    }
                }
                return
            } catch (e: TransportLost) {
                if (SystemClock.elapsedRealtime() - started > 45_000) failures = 0
                if (++failures > 3 || session.closed || !hub.manager.hasPermission(session.usb)) throw e
                val text = "正在重连 · $failures/3"
                app.diagnostic.note("${e.detail} · $text")
                hub.live.value = LiveFeed()
                hub.state.update { if (session.closed) it else it.copy(phase = Phase.RECONNECTING, message = text, reason = e.detail) }
                delay(900L * failures)
            }
        }
        // Stopping in the retry delay never went through a successful port.close().
        currentCoroutineContext().ensureActive()
        if (failures > 0) throw LinkError("重连已停止，机身未确认关闭会话。请核对原图和机身状态，勿直接拔线")
        throw LinkError("连接已取消，尚未建立会话。请先确认机身状态")
    }

    @Synchronized private fun keepAwake(needed: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (needed && scope.isActive && (!wake.isHeld || now - renewed > 240_000)) {
            wake.acquire(10 * 60_000L)
            renewed = now
        } else if (!needed && wake.isHeld) wake.release()
    }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        runCatching {
            val v = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator
                else getSystemService(Vibrator::class.java)
            v.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyStatus(title: String, progress: Progress?) {
        val now = SystemClock.elapsedRealtime()
        if (progress?.ratio != null && now - notified < 700) return
        notified = now
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.areNotificationsEnabled()) manager.notify(NOTIFICATION, notification(title, progress))
    }

    private fun notification(title: String, p: Progress?): Notification {
        val main = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun action(key: String) = PendingIntent.getService(this, 0,
            Intent(this, LinkService::class.java).setAction(key), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_link).setContentTitle("Fujilink · $title")
            .setContentText(if (hub.paused.value && p != null) "完成当前文件后暂停" else "USB 有线连接")
            .setContentIntent(main).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, if (hub.paused.value) "继续" else "暂停", action(PAUSE))
            .apply {
                if (hub.active?.mode != Mode.TETHER) addAction(0, "断开", action(STOP))
                if (p != null) setProgress(100, ((p.ratio ?: 0f) * 100).toInt(), p.ratio == null)
            }.build()
    }

    override fun onDestroy() {
        scope.cancel()
        keepAwake(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "camera"
        const val NOTIFICATION = 527
        const val STOP = "studio.fujilink.STOP"
        const val PAUSE = "studio.fujilink.PAUSE"
    }
}
