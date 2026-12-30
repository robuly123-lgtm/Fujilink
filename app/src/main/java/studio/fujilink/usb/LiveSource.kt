package studio.fujilink.usb

import studio.fujilink.R
import studio.fujilink.core.LinkError
import studio.fujilink.core.RemotePhoto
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
    fun stopForCapture(photo: RemotePhoto) = stop()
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
    private var recoverable = false
    private var resuming = false
    private var unresolved = false
    private var retry = 0
    private var deadline = 0L
    private var next = 0L
    private var previous: ByteArray? = null
    private var interruptedFrame: ByteArray? = null

    private fun stop(capture: RemotePhoto? = null) {
        if (!running) return
        // A failed stop can leave the last read-only JPEG on the same handle
        // through another successful OpenCapture. Do not call it a new frame.
        if (previous != null && source?.previewCleanupActive != true) interruptedFrame = previous
        previous = null
        running = false
        try {
            if (capture == null) source?.stop() else source?.stopForCapture(capture)
        } catch (e: PtpRefused) {
            failed = true
            unresolved = true
            trace(e.detail)
            publish(LiveFeed(issue = tr(R.string.live_stop_unconfirmed), retryable = true))
        }
    }

    private fun problem(reason: String, temporary: Boolean = false) {
        failed = true
        recoverable = temporary
        resuming = false
        trace(reason)
        publish(LiveFeed(issue = reason))
        stop()
    }

    // The shutter can interrupt a frame *before* its ObjectAdded reaches the USB owner.
    // A completed still transfer gives that temporary failure one fresh start window.
    fun afterCapture() {
        if (source == null || unresolved || running || (failed && !recoverable)) return
        failed = false
        recoverable = false
        resuming = true
        trace(tr(R.string.trace_live_resuming))
    }

    // Called before a file transfer or on leaving the monitor. A stale frame must never
    // be displayed as a live image during a long download.
    fun suspendPreview(capture: RemotePhoto? = null) {
        if (running) {
            publish(LiveFeed())
            stop(capture)
        }
    }

    fun tick(now: Long, visible: Boolean, attempt: Int): Boolean {
        val retryRequested = attempt != retry
        if (retryRequested) {
            retry = attempt
            failed = false
            recoverable = false
            resuming = false
        }
        if (unresolved) {
            // User retry first confirms the previous stop. No new capture is started
            // unless the camera accepts that termination.
            if (!retryRequested) return false
            try { source?.stop() } catch (e: PtpRefused) {
                failed = true
                trace(e.detail)
                publish(LiveFeed(issue = tr(R.string.live_stop_unconfirmed), retryable = true))
                return false
            }
            unresolved = false
            failed = false
            running = false
            previous = null
            publish(LiveFeed())
        }
        if (!visible || source == null) {
            suspendPreview()
            return false
        }
        if (failed) return false
        if (!running) {
            running = true
            deadline = now + if (resuming) 6000 else 2500
            next = now
            publish(LiveFeed())
        }
        if (now < next) return true
        next = now + 65
        try {
            val frame = source.read()
            val fresh = frame != null && (source.newObjectPerRead ||
                (!frame.contentEquals(previous) && !frame.contentEquals(interruptedFrame)))
            if (fresh) {
                resuming = false
                interruptedFrame = null
                previous = frame
                deadline = now + 2500
                publish(LiveFeed(frame, now))
            } else if (now >= deadline) {
                val stuck = frame != null && !source.previewCleanupActive &&
                    (frame.contentEquals(previous) || frame.contentEquals(interruptedFrame))
                problem(tr(when {
                    stuck -> R.string.live_stale_readonly
                    previous == null -> R.string.live_no_frame
                    source.previewCleanupActive -> R.string.live_stale_cleared
                    else -> R.string.live_stale_readonly
                }), temporary = !stuck)
            }
        } catch (e: TransportLost) {
            throw e
        } catch (e: LinkError) {
            // The body may still be processing the shot or showing image review when
            // OpenCapture resumes. Yield to still events between short retries; stop
            // retrying at the existing deadline and never retry access denials.
            val temporary = e is PtpRefused && e.operation in listOf(0x101c, Op.INFO, Op.OBJECT) &&
                e.response in listOf(0x2019, 0xa001, 0xa002)
            if (temporary && now < deadline) {
                next = minOf(deadline, now + if (resuming) 400 else 250)
                return true
            }
            problem(tr(R.string.live_unavailable_prefix, e.detail), temporary)
        }
        return running
    }
}
