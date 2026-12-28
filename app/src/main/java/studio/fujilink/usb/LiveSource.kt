package studio.fujilink.usb

import studio.fujilink.core.LinkError
import studio.fujilink.core.TransportLost

/** Driven by the existing USB owner, never by the screen or by a second camera connection. */
internal interface LiveSource {
    /** True only when the previous object's release was acknowledged before this frame. */
    val newObjectPerRead: Boolean get() = false
    fun read(): ByteArray?
    fun stop()
}

internal data class LiveFeed(
    val jpeg: ByteArray? = null, val at: Long = 0, val issue: String? = null, val retryable: Boolean = true,
)

internal class LiveMonitor(
    private val source: LiveSource?,
    private val publish: (LiveFeed) -> Unit,
    private val trace: (String) -> Unit,
) {
    private var running = false
    private var failed = false
    private var unresolved = false
    private var retry = 0
    private var deadline = 0L
    private var next = 0L
    private var previous: ByteArray? = null

    private fun stop() {
        previous = null
        if (!running) return
        running = false
        try { source?.stop() } catch (e: PtpRefused) {
            failed = true
            unresolved = true
            trace(e.detail)
            publish(LiveFeed(issue = "机身未确认结束取景，请核对原图后安全重连", retryable = false))
        }
    }

    private fun problem(reason: String) {
        failed = true
        trace(reason)
        publish(LiveFeed(issue = reason))
        stop()
    }

    // Called before a file transfer or on leaving the monitor. A stale frame must never
    // be displayed as a live image during a long download.
    fun suspendPreview() {
        if (running) {
            publish(LiveFeed())
            stop()
        }
    }

    fun tick(now: Long, visible: Boolean, attempt: Int): Boolean {
        if (unresolved) return false
        if (attempt != retry) {
            retry = attempt
            failed = false
        }
        if (!visible || source == null) {
            suspendPreview()
            return false
        }
        if (failed) return false
        if (!running) {
            running = true
            deadline = now + 2500
            next = now
            publish(LiveFeed())
        }
        if (now < next) return true
        next = now + 65
        try {
            val frame = source.read()
            val fresh = frame != null && (source.newObjectPerRead || !frame.contentEquals(previous))
            if (fresh) {
                previous = frame
                deadline = now + 2500
                publish(LiveFeed(frame, now))
            } else if (now >= deadline) {
                problem(if (previous == null) "机身未提供取景画面，请退出相机菜单或回放"
                    else "取景画面未刷新，已停止显示旧画面")
            }
        } catch (e: TransportLost) {
            throw e
        } catch (e: LinkError) {
            problem("实时取景不可用：${e.detail}")
        }
        return running
    }
}
