package studio.fujilink.usb

import studio.fujilink.R
import studio.fujilink.core.TransportLost
import studio.fujilink.core.tr
import java.nio.ByteBuffer

internal const val BULK_BYTES = 16 * 1024

/** A transport completion must identify exactly the request whose buffer is now readable. */
internal interface BulkQueue {
    fun submit(slot: Int, buffer: ByteBuffer): Boolean
    fun awaitSlot(): Int
}

/** Android has one completion queue for both endpoints. Never requeue the event
 * buffer until its contents have been handed to the event consumer. */
internal class UsbCompletions<T : Any> {
    private val bulk = MutableList<T?>(BulkReadAhead.DEPTH) { null }
    private var interrupt: T? = null
    var eventReady = false
        private set
    val needsEvent get() = !eventReady && interrupt == null

    fun queuedEvent(request: T) {
        check(needsEvent)
        interrupt = request
    }

    fun queuedBulk(slot: Int, request: T) {
        check(bulk[slot] == null)
        bulk[slot] = request
    }

    fun complete(request: T): Int? {
        if (request === interrupt) {
            interrupt = null
            eventReady = true
            return null
        }
        val slot = bulk.indexOfFirst { it === request }
        if (slot < 0) throw TransportLost(tr(R.string.usb_prefetch_unknown_request))
        bulk[slot] = null
        return slot
    }

    fun consumeEvent() {
        check(eventReady)
        eventReady = false
    }

    fun outstanding() = bulk.filterNotNull().toMutableSet().also { set -> interrupt?.let(set::add) }
}

/** Copy direct USB buffers straight into the reusable transfer window. */
internal interface BufferSink : (ByteArray, Int, Int) -> Unit {
    fun putBuffer(source: ByteBuffer)
}

/**
 * Only the body of a known-length GetObject transaction is queued. Outstanding
 * capacity is charged against the length before submission. Leave the last block,
 * zero packet (if present) and response to the ordinary synchronous PTP reader.
 * All calls run on the USB owner, including completion and delivery.
 */
internal class BulkReadAhead(private val queue: BulkQueue) {
    companion object {
        const val DEPTH = 8
        const val MIN_BYTES = 1024 * 1024L
    }
    private val buffers = Array(DEPTH) { ByteBuffer.allocateDirect(BULK_BYTES) }
    var enabled = true
        private set

    fun read(bytes: Long, consume: (ByteBuffer) -> Unit) {
        var remaining = bytes
        var head = 0
        var pending = 0
        try {
            while (true) {
                while (enabled && pending < DEPTH && remaining > (pending + 1) * BULK_BYTES) {
                    val slot = (head + pending) % DEPTH
                    val target = buffers[slot]
                    target.clear()
                    if (!queue.submit(slot, target)) {
                        // A rejected request owns no bytes. Drain every accepted one
                        // before returning the endpoint to synchronous reads.
                        enabled = false
                        break
                    }
                    pending++
                }
                if (pending == 0) return
                if (queue.awaitSlot() != head) throw TransportLost(tr(R.string.usb_prefetch_out_of_order))
                val completed = buffers[head]
                val count = completed.position()
                if (count !in 1..BULK_BYTES) throw TransportLost(tr(R.string.usb_prefetch_bad_length))
                remaining -= count
                completed.flip()
                consume(completed)
                pending--
                head = (head + 1) % DEPTH
            }
        } catch (e: Exception) {
            // Uncertain in-flight state: never guess an offset or replay on this pipe.
            enabled = false
            if (e is TransportLost) throw e
            throw TransportLost(tr(R.string.usb_prefetch_interrupted), e)
        }
    }
}
