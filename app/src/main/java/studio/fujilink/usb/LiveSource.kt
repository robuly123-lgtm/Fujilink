package studio.fujilink.usb

import studio.fujilink.R
import studio.fujilink.core.LinkError
import studio.fujilink.core.TransportLost
import studio.fujilink.core.tr

/** Driven by the existing USB owner, never by the screen or by a second camera connection. */
internal interface LiveSource {
    /** True only when the previous object's release was acknowledged before this frame. */
    val newObjectPerRead: Boolean get() = false
    /** True only when this session is still allowed to clear the transient preview object. */
    val previewCleanupActive: Boolean get() = false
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
            publish(LiveFeed(issue = tr(R.string.live_stop_unconfirmed), retryable = false))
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
                problem(tr(when {
                    previous == null -> R.string.live_no_frame
                    source.previewCleanupActive -> R.string.live_stale_cleared
                    else -> R.string.live_stale_readonly
                }))
            }
        } catch (e: TransportLost) {
            throw e
        } catch (e: LinkError) {
            // The body may still be processing the shot when OpenCapture resumes.
            // Yield to still events between attempts; never retry a denied operation.
            if (e is PtpRefused && e.operation == 0x101c && e.response == 0x2019 && now < deadline) {
                next = minOf(deadline, now + 250)
                return true
            }
            problem(tr(R.string.live_unavailable_prefix, e.detail))
        }
        return running
    }
}
