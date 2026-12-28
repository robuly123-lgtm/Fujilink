package studio.fujilink

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import studio.fujilink.core.IntegrityError
import studio.fujilink.core.asHex
import studio.fujilink.transfer.Digest
import studio.fujilink.transfer.TransferWindow
import studio.fujilink.transfer.VerifiedStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransferWindowTest {
    companion object {
        @BeforeClass @JvmStatic fun localization() = TestText.install()
    }

    private val block = 256 * 1024

    @Test(timeout = 15_000) fun nextReadOverlapsOrderedWritesWithoutReusingAnOwnedBuffer() = runBlocking {
        val firstWrite = CountDownLatch(1)
        val secondRead = CountDownLatch(1)
        val shared = ByteArray(block)
        val addresses = mutableSetOf<ByteArray>()
        var writes = 0
        TransferWindow().copy(24L * block, { data, offset, length ->
            if (writes == 0) {
                firstWrite.countDown()
                assertTrue(secondRead.await(3, TimeUnit.SECONDS))
            }
            addresses.add(data)
            assertEquals(block, length)
            assertEquals(writes.toByte(), data[offset])
            assertEquals(writes.toByte(), data[offset + length - 1])
            writes++
        }) { put ->
            repeat(24) { i ->
                if (i == 1) assertTrue(firstWrite.await(3, TimeUnit.SECONDS))
                shared.fill(i.toByte())
                put(shared, 0, shared.size)
                if (i == 1) secondRead.countDown()
            }
        }
        assertEquals(24, writes)
        assertTrue(addresses.size in 2..3)
    }

    @Test(timeout = 15_000) fun offsetChunksAndShortTailMatchIndependentDigest() = runBlocking {
        val window = TransferWindow()
        val source = ByteArray(1024 * 1024 + 20) { (it * 7).toByte() }
        for (size in listOf(23L, 1024L * 1024, 16L * 1024 * 1024 + 37)) {
            val expected = MessageDigest.getInstance("SHA-256")
            val result = VerifiedStream(size)
            window.copy(size, result::accept) { put ->
                var remaining = size
                var i = 0
                val sizes = intArrayOf(500, 16 * 1024, 1024 * 1024, 131_072, 1)
                while (remaining > 0) {
                    val n = minOf(remaining, sizes[i % sizes.size].toLong()).toInt()
                    source[7] = i++.toByte()
                    expected.update(source, 7, n)
                    put(source, 7, n)
                    remaining -= n
                }
            }
            assertEquals(Digest(size, expected.digest().asHex()), result.complete())
        }
    }

    @Test(timeout = 15_000) fun errorsAndCancellationDrainBeforeReuse() = runBlocking {
        val window = TransferWindow()
        val bytes = ByteArray(block) { 5 }
        val size = 8L * block
        val diskFull = IOException("ENOSPC")
        val failure = runCatching {
            window.copy(size, { _, _, _ -> throw diskFull }) { put ->
                repeat(8) { put(bytes, 0, block) }
            }
        }.exceptionOrNull()
        // Coroutines may copy an IOException while recovering its stack trace.
        assertTrue(failure is IOException)
        assertEquals(diskFull.message, failure?.message)
        for (chunks in listOf(7, 9)) {
            val problem = runCatching {
                window.copy(size, { _, _, _ -> }) { put -> repeat(chunks) { put(bytes, 0, block) } }
            }.exceptionOrNull()
            assertTrue(problem is IntegrityError)
        }
        var drained = 0
        val cancelled = launch {
            val caller = currentCoroutineContext().job
            window.copy(size, { _, _, n -> drained += n }) { put ->
                put(bytes, 0, block)
                caller.cancel()
                put(bytes, 0, block)
            }
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(block, drained)
        val again = VerifiedStream(size)
        window.copy(size, again::accept) { put -> repeat(8) { put(bytes, 0, block) } }
        assertEquals(size, again.complete().size)
    }

    @Test(timeout = 10_000) fun suspendedInputCanCancelAndDrainsPartialBlockBeforeNextPhoto() = runBlocking {
        val window = TransferWindow()
        val bytes = ByteArray(block) { 7 }
        val reading = CompletableDeferred<Unit>()
        var drained = 0
        val copy = launch {
            window.copy(4L * block, { _, _, n -> drained += n }) { put ->
                put(bytes, 0, 91)
                reading.complete(Unit)
                awaitCancellation()
            }
        }
        reading.await()
        withTimeout(3000) { copy.cancelAndJoin() }
        assertEquals(91, drained)
        val next = VerifiedStream(4L * block)
        window.copy(4L * block, next::accept) { put -> repeat(4) { put(bytes, 0, block) } }
        assertEquals(4L * block, next.complete().size)
    }
}
