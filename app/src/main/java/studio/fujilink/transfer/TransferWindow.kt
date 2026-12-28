package studio.fujilink.transfer

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import studio.fujilink.R
import studio.fujilink.core.IntegrityError
import studio.fujilink.core.tr
import studio.fujilink.usb.BufferSink
import studio.fujilink.usb.Sink
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicReference

/**
 * The calling coroutine remains the only USB owner. While it fetches the next
 * block, one ordered consumer hashes and writes the previous block. Both Android
 * camera backends reuse their input buffer as soon as the callback returns.
 */
internal class TransferWindow {
    companion object { const val MIN_BYTES = 1024 * 1024L }
    private class Block {
        val data = ByteArray(256 * 1024)
        var used = 0
    }

    private val pool by lazy { List(3) { Block() } }
    private val lease = Mutex()
    private val writer = Dispatchers.IO.limitedParallelism(1)

    suspend fun copy(size: Long, consume: Sink, read: suspend (Sink) -> Unit) {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (size < MIN_BYTES) {
            read { data, offset, count ->
                caller.ensureActive()
                consume(data, offset, count)
            }
            return
        }
        lease.withLock {
            caller.ensureActive()
            val free = ArrayBlockingQueue(pool.size, false, pool)
            val ready = Channel<Block>(pool.size)
            val failure = AtomicReference<Throwable?>()
            var current: Block? = null
            var remaining = size
            fun submit(block: Block) {
                // Every block has a single owner: free, current, ready, or consumer.
                check(ready.trySend(block).isSuccess)
                current = null
            }
            // Enter the drain loop before the reader starts, even on cancellation.
            // The first receive suspends until input arrives; consumption runs on IO.
            // Keep this a child of the caller, and leave the USB read cancellable.
            val worker = CoroutineScope(caller).launch(writer, start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) {
                    for (block in ready) try {
                        if (failure.get() == null) consume(block.data, 0, block.used)
                    } catch (error: Throwable) {
                        failure.compareAndSet(null, error)
                    } finally {
                        block.used = 0
                        free.add(block)
                    }
                }
            }
            val input = object : BufferSink {
                override fun invoke(data: ByteArray, offset: Int, count: Int) {
                    if (offset < 0 || count < 0 || offset > data.size - count)
                        throw IntegrityError(tr(R.string.transfer_chunk_invalid))
                    append(data, null, offset, count)
                }
                override fun putBuffer(source: ByteBuffer) {
                    append(null, source, 0, source.remaining())
                }
                private fun append(data: ByteArray?, direct: ByteBuffer?, offset: Int, count: Int) {
                    if (count > remaining) throw IntegrityError(tr(R.string.transfer_chunk_invalid))
                    var start = offset
                    val end = start + count
                    while (start < end) {
                        caller.ensureActive()
                        failure.get()?.let { throw it }
                        val block = current ?: free.take().also { current = it }
                        val n = minOf(end - start, block.data.size - block.used)
                        if (direct != null) direct.get(block.data, block.used, n)
                        else checkNotNull(data).copyInto(block.data, block.used, start, start + n)
                        start += n
                        block.used += n
                        if (block.used == block.data.size) submit(block)
                    }
                    remaining -= count
                }
            }
            try {
                read(input)
            } finally {
                current?.let(::submit)
                ready.close()
                // Never return a block or close a descriptor while the writer owns it.
                withContext(NonCancellable) { worker.join() }
            }
            failure.get()?.let { throw it }
            if (remaining != 0L) throw IntegrityError(tr(R.string.integrity_size_mismatch))
        }
    }
}
