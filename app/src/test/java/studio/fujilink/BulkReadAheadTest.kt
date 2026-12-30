package studio.fujilink

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import studio.fujilink.core.*
import studio.fujilink.transfer.TransferWindow
import studio.fujilink.transfer.VerifiedStream
import studio.fujilink.usb.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

class BulkReadAheadTest {
    companion object {
        @BeforeClass @JvmStatic fun localization() = TestText.install()
    }

    /** Test-only USB endpoint. Checks all transfer boundaries, including the response. */
    private class Endpoint(size: Int = 2 * 1024 * 1024 + 91, val first: Int = 500) : Wire, BulkQueue {
        val payload = ByteArray(size) { (it * 37 + (it ushr 11)).toByte() }
        override val packet = 512
        override val readAhead = BulkReadAhead(this)
        val operations = mutableListOf<Int>()
        val queued = ArrayDeque<Int>()
        val addresses = arrayOfNulls<ByteBuffer>(BulkReadAhead.DEPTH)
        var submitted = 0
        var highWater = 0
        var offset = 0
        var rejectAt = -1
        var failAt = -1
        var reorder = false
        var empty = false
        var short = false
        var loseResponse = false
        var declared = size
        private var tx = 0
        private var header = false
        private var body = false
        private var response = false

        override fun send(data: ByteArray) {
            check(!response && !header && !body && queued.isEmpty())
            val b = little(data)
            operations.add(b.getShort(6).toInt())
            tx = b.getInt(8)
            header = operations.last() == Op.OBJECT
            response = !header
            offset = 0
        }

        override fun receive(data: ByteArray, length: Int): Int {
            check(queued.isEmpty() && length <= BULK_BYTES)
            if (header) {
                little(data).putInt(declared + 12).putShort(2).putShort(Op.OBJECT.toShort()).putInt(tx)
                payload.copyInto(data, 12, 0, first)
                offset = first
                header = false
                body = true
                return first + 12
            }
            if (body) {
                check(length <= declared - offset)
                payload.copyInto(data, 0, offset, offset + length)
                offset += length
                if (offset == declared) { body = false; response = true }
                return length
            }
            check(response)
            if (loseResponse && operations.last() == Op.OBJECT) return -1
            little(data).putInt(12).putShort(3).putShort(0x2001).putInt(tx)
            response = false
            return 12
        }

        override fun submit(slot: Int, buffer: ByteBuffer): Boolean {
            check(body && slot !in queued && buffer.isDirect && buffer.remaining() == BULK_BYTES)
            check(offset + BULK_BYTES < declared)
            if (submitted == rejectAt) return false
            val old = addresses[slot]
            check(old == null || old === buffer)
            addresses[slot] = buffer
            val count = when {
                empty -> 0
                short && submitted % 3 == 1 -> 512
                else -> BULK_BYTES
            }
            buffer.put(payload, offset, count)
            offset += count
            submitted++
            queued.addLast(slot)
            highWater = maxOf(highWater, queued.size)
            return true
        }

        override fun awaitSlot(): Int {
            if (submitted == failAt) throw TimeoutException()
            return if (reorder) queued.removeLast() else queued.removeFirst()
        }
    }

    @Test fun orderedWindowMatchesBothPassesIncludingSplitHeaderShortReadsAndOddTail() = runBlocking {
        val window = TransferWindow()
        for (first in listOf(0, 500)) for (tail in listOf(0, 1, 37, BULK_BYTES - 1)) {
            val wire = Endpoint(1024 * 1024 + first + tail, first)
            wire.short = tail == 37
            val pipe = PtpPipe(wire) {}
            pipe.open()
            val size = wire.payload.size.toLong()
            val stored = ByteArrayOutputStream()
            val original = VerifiedStream(size, stored)
            window.copy(size, original::accept) { pipe.objectStream(1, size, it) }
            assertEquals(0, wire.submitted)
            val second = VerifiedStream(size)
            window.copy(size, second::accept) { pipe.objectStream(1, size, true, it) }
            assertArrayEquals(wire.payload, stored.toByteArray())
            val reference = MessageDigest.getInstance("SHA-256").digest(wire.payload).asHex()
            assertEquals(reference, original.complete().sha256)
            assertEquals(reference, second.complete().sha256)
            assertEquals(8, wire.highWater)
            assertTrue(wire.queued.isEmpty())
            assertTrue(pipe.close())
            assertEquals(listOf(Op.OPEN, Op.OBJECT, Op.OBJECT, Op.CLOSE), wire.operations)
        }
    }

    @Test fun rejectionDrainsAcceptedSlotsThenUsesSynchronousRemainderAndStaysDisabled() {
        for (limit in listOf(0, 2, 7, 67)) {
            val wire = Endpoint().apply { rejectAt = limit }
            val pipe = PtpPipe(wire) {}
            pipe.open()
            repeat(2) {
                val out = ByteArrayOutputStream()
                pipe.objectStream(1, wire.payload.size.toLong(), true, out::write)
                assertArrayEquals(wire.payload, out.toByteArray())
                assertFalse(wire.readAhead.enabled)
                assertEquals(limit, wire.submitted)
                assertTrue(wire.queued.isEmpty())
            }
            assertTrue(pipe.close())
        }
    }

    @Test fun sharedCompletionQueueRetainsInterruptExactlyOnceAndIdentifiesOutstandingRequests() {
        val done = UsbCompletions<Any>()
        val event = Any()
        val slots = List(4) { Any() }
        assertTrue(done.needsEvent)
        done.queuedEvent(event)
        slots.forEachIndexed(done::queuedBulk)
        assertEquals(5, done.outstanding().size)
        assertEquals(0, done.complete(slots[0]))
        assertNull(done.complete(event))
        assertTrue(done.eventReady)
        assertFalse(done.needsEvent)
        assertThrows(IllegalStateException::class.java) { done.queuedEvent(event) }
        assertThrows(TransportLost::class.java) { done.complete(event) }
        assertThrows(TransportLost::class.java) { done.complete(slots[0]) }
        done.queuedBulk(0, slots[0])
        assertEquals(slots.toSet(), done.outstanding())
        for (index in listOf(1, 2, 3, 0)) assertEquals(index, done.complete(slots[index]))
        assertTrue(done.outstanding().isEmpty())
        done.consumeEvent()
        assertTrue(done.needsEvent)
        assertThrows(IllegalStateException::class.java) { done.consumeEvent() }
        done.queuedEvent(event)
        assertEquals(setOf(event), done.outstanding())
    }

    @Test fun cancellationDrainsTheSubmittedReadsAndNextTransactionStartsAtItsHeader() {
        val wire = Endpoint()
        val pipe = PtpPipe(wire) {}
        pipe.open()
        val size = wire.payload.size.toLong()
        assertThrows(CancellationException::class.java) {
            pipe.objectStream(1, size, true) { _, _, _ ->
                if (wire.submitted > 6) throw CancellationException("cancel")
            }
        }
        assertTrue(wire.queued.isEmpty())
        val out = ByteArrayOutputStream()
        pipe.objectStream(2, size, true, out::write)
        assertArrayEquals(wire.payload, out.toByteArray())
        assertTrue(pipe.close())
    }

    @Test fun conflictingObjectLengthNeverBecomesAnOrdinaryDisconnect() {
        for (delta in listOf(-1, 1)) {
            val wire = Endpoint().apply { declared += delta; loseResponse = true }
            val pipe = PtpPipe(wire) {}
            pipe.open()
            assertThrows(IntegrityError::class.java) {
                pipe.objectStream(1, wire.payload.size.toLong(), true) { _, _, _ -> }
            }
            assertTrue(pipe.interrupted)
            assertEquals(0, wire.submitted)
            assertFalse(pipe.close())
        }
    }

    @Test fun timeoutUnexpectedCompletionEmptySlotAndLostResponsePoisonThePipe() {
        for (failure in 0..3) {
            val wire = Endpoint().apply {
                when (failure) {
                    0 -> failAt = BulkReadAhead.DEPTH + 3
                    1 -> reorder = true
                    2 -> empty = true
                    3 -> loseResponse = true
                }
            }
            val pipe = PtpPipe(wire) {}
            pipe.open()
            assertThrows(TransportLost::class.java) {
                pipe.objectStream(1, wire.payload.size.toLong(), true) { _, _, _ -> }
            }
            assertTrue(pipe.interrupted)
            assertThrows(TransportLost::class.java) { pipe.data(Op.STORES) }
            assertFalse(pipe.close())
            assertEquals(listOf(Op.OPEN, Op.OBJECT), wire.operations)
        }
    }

    @Test fun consumerFailureDrainsAllPayloadAndResponseBeforeNextCommand() {
        val wire = Endpoint()
        val pipe = PtpPipe(wire) {}
        pipe.open()
        var calls = 0
        val error = assertThrows(IOException::class.java) {
            pipe.objectStream(1, wire.payload.size.toLong(), true) { _, _, _ ->
                if (++calls == 4) throw IOException("write failed")
            }
        }
        assertEquals("write failed", error.message)
        assertEquals(4, calls)
        assertEquals(wire.payload.size, wire.offset)
        assertTrue(wire.queued.isEmpty())
        assertTrue(pipe.close())
    }

    @Test fun bothLargeReadsCanUseAllEightSlotsAndRemainIndependent() = runBlocking {
        val wire = Endpoint(14_512_119)
        val pipe = PtpPipe(wire) {}
        val window = TransferWindow()
        val size = wire.payload.size.toLong()
        pipe.open()
        repeat(2) { pass ->
            wire.short = pass == 1
            wire.highWater = 0
            val original = VerifiedStream(size)
            window.copy(size, original::accept) { pipe.objectStream(1, size, true, it) }
            assertEquals(128 * 1024, wire.highWater * BULK_BYTES)
            assertTrue(wire.queued.isEmpty())
            assertEquals(MessageDigest.getInstance("SHA-256").digest(wire.payload).asHex(), original.complete().sha256)
        }
        assertTrue(pipe.close())
        assertEquals(listOf(Op.OPEN, Op.OBJECT, Op.OBJECT, Op.CLOSE), wire.operations)
    }

    @Test fun noSpeculationForSmallOrMismatchedObjectsOrLiveHandle() {
        for (case in 0..2) {
            val wire = Endpoint(if (case == 0) 1_000_000 else 1_100_000)
            val pipe = PtpPipe(wire) {}
            pipe.open()
            if (case == 1) wire.declared--
            val action = {
                pipe.objectStream(if (case == 2) FUJI_LIVE_HANDLE else 9,
                    wire.payload.size.toLong(), true) { _, _, _ -> }
            }
            if (case == 1) assertThrows(IntegrityError::class.java) { action() } else action()
            assertEquals(0, wire.submitted)
            assertTrue(pipe.close())
        }
    }
}
