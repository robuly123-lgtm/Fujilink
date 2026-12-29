package studio.fujilink

import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import studio.fujilink.core.*
import studio.fujilink.usb.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset

class ProtocolTest {
    companion object {
        @BeforeClass @JvmStatic fun localization() = TestText.install()
    }

    private class Packets : Wire {
        val sent = mutableListOf<ByteArray>()
        val received = ArrayDeque<ByteArray>()
        override val packet = 512
        override fun send(data: ByteArray) { sent.add(data) }
        override fun receive(data: ByteArray, length: Int): Int {
            if (received.isEmpty()) return -1
            val packet = received.removeFirst()
            require(packet.size <= length)
            packet.copyInto(data)
            return packet.size
        }
    }

    private fun header(type: Int, code: Int, tx: Int, length: Int = 12) = little(ByteArray(12))
        .putInt(length).putShort(type.toShort()).putShort(code.toShort()).putInt(tx).array()
    private fun ok(tx: Int) = header(3, 0x2001, tx)

    @Test fun standardPtpOpensThenReadsHeaderPlusPayloadAndCloses() {
        val w = Packets()
        val payload = ByteArray(8320) { it.toByte() }
        w.received.addAll(listOf(ok(0), header(2, Op.OBJECT, 1, payload.size+12) + payload.take(500).toByteArray(),
            payload.copyOfRange(500,8320), ok(1), ok(2)))
        val pipe = PtpPipe(w) {}
        pipe.open()
        val output = ByteArrayOutputStream()
        pipe.objectStream(54, payload.size.toLong(), output::write)
        pipe.close()
        assertArrayEquals(payload, output.toByteArray())
        assertEquals("10000000010002100000000001000000", w.sent[0].asHex())
        assertEquals("10000000010009100100000036000000", w.sent[1].asHex())
        assertEquals("0c0000000100031002000000", w.sent[2].asHex())
    }

    @Test fun occupiedSessionIsClosedAndReopenedOnce() {
        val w = Packets()
        w.received.addAll(listOf(header(3, 0x201e, 0), ok(0), ok(0)))
        val pipe = PtpPipe(w) {}
        pipe.open()
        assertEquals(listOf(Op.OPEN, Op.CLOSE, Op.OPEN), w.sent.map { little(it).getShort(6).toInt() })
        assertEquals(0, little(w.sent[1]).getInt(8))
    }

    @Test fun occupiedSessionWithRefusedCloseStillFailsClosed() {
        val w = Packets()
        w.received.addAll(listOf(header(3, 0x201e, 0), header(3, 0x2003, 0), header(3, 0x201e, 0)))
        val pipe = PtpPipe(w) {}
        val e = assertThrows(PtpRefused::class.java) { pipe.open() }
        assertEquals(0x201e, e.response)
        assertEquals(listOf(Op.OPEN, Op.CLOSE, Op.OPEN), w.sent.map { little(it).getShort(6).toInt() })
    }

    @Test fun objectStreamNeverRequestsMoreThanSixteenKiBAtOnce() {
        val w = object : Wire {
            override val packet = 512
            val sent = mutableListOf<ByteArray>()
            var maxRequest = 0
            val payload = ByteArray(70_001) { (it * 13).toByte() }
            private val queue = ArrayDeque<ByteArray>().apply {
                add(header(3, 0x2001, 0))
                add(header(2, Op.OBJECT, 1, payload.size + 12) + payload.copyOfRange(0, 500))
                var at = 500
                while (at < payload.size) {
                    val n = minOf(16_384, payload.size - at)
                    add(payload.copyOfRange(at, at + n))
                    at += n
                }
                add(header(3, 0x2001, 1))
            }
            override fun send(data: ByteArray) { sent.add(data) }
            override fun receive(data: ByteArray, length: Int): Int {
                maxRequest = maxOf(maxRequest, length)
                val next = queue.removeFirst()
                require(next.size <= length) { "packet ${next.size} exceeds request $length" }
                next.copyInto(data)
                return next.size
            }
        }
        val pipe = PtpPipe(w) {}
        pipe.open()
        val out = ByteArrayOutputStream()
        pipe.objectStream(9, w.payload.size.toLong(), out::write)
        assertArrayEquals(w.payload, out.toByteArray())
        assertEquals(16 * 1024, w.maxRequest)
        assertEquals(listOf(Op.OPEN, Op.OBJECT), w.sent.map { little(it).getShort(6).toInt() })
    }
    @Test fun separateHeaderAndZeroPacketAreAllowed() {
        val w = Packets()
        w.received.addAll(listOf(ok(0), header(2, Op.HANDLES, 1, 20),
            little(ByteArray(8)).putInt(1).putInt(0x10000003).array(), byteArrayOf(), ok(1)))
        val pipe = PtpPipe(w) {}
        pipe.open()
        assertArrayEquals(intArrayOf(0x10000003), PtpData(pipe.data(Op.HANDLES, -1,0,0)).ids())
    }

    @Test fun diskErrorStillDrainsTransaction() {
        val bus = Packets()
        bus.received.addAll(listOf(ok(0), header(2,Op.OBJECT,1,1012),ByteArray(500),ByteArray(500),
            ok(1), header(2,Op.STORES,2,16)+ByteArray(4),ok(2)))
        val p = PtpPipe(bus) {}
        p.open()
        assertThrows(IOException::class.java) { p.objectStream(1,1000) { _,_,_ -> throw IOException("ENOSPC") } }
        assertEquals(0, PtpData(p.data(Op.STORES)).ids().size)
    }

    @Test fun malformedAndRefusedPacketsFailClosed() {
        val bus = Packets()
        val p = PtpPipe(bus) {}
        bus.received.addAll(listOf(ok(0), header(3,0x200f,1), header(2,Op.OBJECT,22,23)))
        p.open()
        assertEquals(0x200f, assertThrows(PtpRefused::class.java) { p.data(Op.INFO,1) }.response)
        assertThrows(TransportLost::class.java) { p.objectStream(7,11) { _,_,_ -> } }
        assertThrows(TransportLost::class.java) { p.data(Op.STORES) }
        assertThrows(LinkError::class.java) { PtpData(byteArrayOf(-1,-1,-1,-1)).ids() }
        assertThrows(LinkError::class.java) { PtpData(byteArrayOf(100,0,0)).string() }
        assertThrows(LinkError::class.java) { PtpData(ByteArray(4)).photo("a", 1) }
    }

    @Test fun rejectsCameraDestructiveOrUnknownOperations() {
        val bus = Packets()
        val pipe = PtpPipe(bus) {}
        for (op in listOf(0x100b, 0x100c, 0x100d, 0x100e, 0x100f, 0x1016, 0x1018, 0x101c, 0x900c))
            assertThrows(IllegalArgumentException::class.java) { pipe.data(op) }
        assertThrows(IllegalArgumentException::class.java) { pipe.requestCameraPreference(0xd208) }
        assertThrows(IllegalArgumentException::class.java) { pipe.data(Op.PROP,0xdead) }
        assertTrue(bus.sent.isEmpty())
    }

    @Test fun modeAndStorageGuards() {
        val cam = CameraInfo("", "X-T5", "", "", emptySet(), emptySet(),
            listOf(Store(1, "", 5, 9)), isFuji = true)
        validateMode(cam, Mode.READER)
        assertThrows(ModeError::class.java) { validateMode(cam, Mode.TETHER) }
        assertThrows(NeedsTether::class.java) { validateMode(cam.copy(usbMode = 5), Mode.READER) }
        assertThrows(ModeError::class.java) { validateMode(cam.copy(usbMode = 6), Mode.TETHER) }
        validateMode(cam.copy(usbMode = 5), Mode.TETHER)
        assertTrue(isLive(true, FUJI_LIVE, 1))
        assertTrue(isLive(true, 0, FUJI_LIVE_HANDLE))
        assertFalse(isLive(true, FUJI_STILLS, 1))
    }

    @Test fun ptpDatesIncludeTimezone() {
        assertEquals(Instant.parse("2024-04-20T23:00:20.150Z").toEpochMilli(),
            ptpDate("20240421T070020.15+0800"))
        assertEquals(Instant.parse("2024-04-21T07:00:20Z").toEpochMilli(),
            ptpDate("20240421T070020", ZoneOffset.UTC))
        assertEquals(0L, ptpDate("20240230T010000"))
    }

    @Test fun objectAddedAndCaptureComplete() {
        val event = header(4,0x4002,9,16) + little(ByteArray(4)).putInt(15).array()
        assertEquals(CameraEvent(0x4002,15), parseEvent(event, 16))
        assertEquals(CameraEvent(0x400d,null), parseEvent(header(4,0x400d,9),12))
        assertNull(parseEvent(event, 14))
        assertNull(parseEvent(ok(0), 12))
    }

    @Test fun onlyExactWritableFujiDescriptorsQualify() {
        val d = little(ByteArray(20)).putShort(Fuji.MEDIA.toShort()).putShort(4).put(1)
            .putShort(4).putShort(4).put(2).putShort(4)
        for (i in 1..4) d.putShort(i.toShort())
        assertTrue(PtpData(d.array()).writableOne(Fuji.MEDIA,setOf(1,2,3,4)))
        d.put(4, 0)
        assertFalse(PtpData(d.array()).writableOne(Fuji.MEDIA,setOf(1,2,3,4)))
    }

    @Test fun fujiChangeListIsOnlyAHintAndMustBeComplete() {
        assertEquals(false, PtpData(byteArrayOf(0, 0)).fujiBufferChanged())
        val entries = little(ByteArray(14)).putShort(2).putShort(0xd207.toShort()).putInt(1)
            .putShort(0xd20e.toShort()).putInt(8).array()
        assertEquals(true, PtpData(entries).fujiBufferChanged())
        assertNull(PtpData(entries.copyOf(13)).fujiBufferChanged())
        assertNull(PtpData(entries.copyOf(15)).fujiBufferChanged())
        assertNull(PtpData(byteArrayOf(-1, -1)).fujiBufferChanged())
        assertNull(PtpData(byteArrayOf(1)).fujiBufferChanged())
        entries[8] = 0x0c
        assertEquals(false, PtpData(entries).fujiBufferChanged())
        val event = header(4, Fuji.OBJECT_ADDED, 1, 16) + byteArrayOf(90, 0, 0, 0)
        assertEquals(CameraEvent(0xc004, 90), parseEvent(event, event.size))
    }

    @Test fun onlyConnectionPropertiesCanWriteOne() {
        val w = Packets()
        w.received.addAll(listOf(ok(0), ok(1), ok(2)))
        val pipe = PtpPipe(w, Consent(mirror = true, cameraPriority = true)) {}
        pipe.open()
        for (code in listOf(Fuji.CHANGES, Fuji.FREE, Fuji.MODE, 0xd208, 0xd018, 0x500d)) {
            assertThrows(IllegalArgumentException::class.java) { pipe.requestCameraPreference(code) }
        }
        pipe.requestCameraPreference(Fuji.MEDIA)
        pipe.requestCameraPreference(Fuji.PRIORITY)
        assertEquals(5, w.sent.size)
        assertEquals("1000000001001610010000000cd20000", w.sent[1].asHex())
        assertEquals("0e00000002001610010000000100", w.sent[2].asHex())
        assertEquals("10000000010016100200000007d20000", w.sent[3].asHex())
        assertEquals("0e00000002001610020000000100", w.sent[4].asHex())
    }

    @Test fun noPropertyWriteInReaderOrDefaultTetherSession() {
        for (choice in listOf(null, Consent(), Consent(monitor = true))) {
            val w = Packets()
            w.received.add(ok(0))
            val pipe = PtpPipe(w, choice) {}
            pipe.open()
            for (property in listOf(Fuji.MEDIA, Fuji.PRIORITY)) {
                assertThrows(ModeError::class.java) { pipe.requestCameraPreference(property) }
            }
            assertEquals(1, w.sent.size)
        }
    }

    @Test fun lostReplyNeverReplaysPreferenceEvenAcrossReconnect() {
        val consent = Consent(mirror = true)
        val w = Packets()
        w.received.add(ok(0))
        val pipe = PtpPipe(w, consent) {}
        pipe.open()
        assertThrows(ModeError::class.java) { pipe.requestCameraPreference(Fuji.PRIORITY) }
        assertThrows(TransportLost::class.java) { pipe.requestCameraPreference(Fuji.MEDIA) }
        assertThrows(ModeError::class.java) { pipe.requestCameraPreference(Fuji.MEDIA) }
        assertEquals(3, w.sent.size)
        val again = PtpPipe(w, consent) {}
        w.received.add(ok(0))
        again.open()
        assertThrows(ModeError::class.java) { again.requestCameraPreference(Fuji.MEDIA) }
        assertEquals(4, w.sent.size)
    }

    @Test fun reopenChecksRequestedValuesWithoutIssuingAnotherWrite() {
        val info = CameraInfo("c", "X-T5", "", "", emptySet(), emptySet(), emptyList(),
            mediaRecord = 1, priority = 1)
        val consent = Consent(mirror = true, cameraPriority = true)
        consent.verifyReopened(info)
        assertThrows(ModeError::class.java) { consent.verifyReopened(info.copy(mediaRecord = 4)) }
        assertThrows(ModeError::class.java) { consent.verifyReopened(info.copy(priority = null)) }
        Consent().verifyReopened(info.copy(mediaRecord = 4, priority = 2))
    }

    @Test fun partialCommandAbandonsWireWithoutFurtherTraffic() {
        val w = Packets()
        w.received.add(ok(0))
        val pipe = PtpPipe(object : Wire by w {
            override fun send(data: ByteArray) {
                w.send(data)
                if (w.sent.size > 1) throw TransportLost("short write")
            }
        }) {}
        pipe.open()
        assertThrows(TransportLost::class.java) { pipe.data(Op.HANDLES, 3, 0, 0) }
        pipe.close()
        assertEquals(2, w.sent.size)
    }

    @Test fun optionalBufferPollIsDisabledAfterTransportErrorUntilNewConnection() {
        val session = SessionQueue("usb", Mode.TETHER)
        assertThrows(TransportLost::class.java) {
            session.checkBufferChange { throw TransportLost("timeout") }
        }
        assertFalse(session.checkBufferChange { error("must not query again") })
        assertFalse(SessionQueue("usb", Mode.READER).checkBufferChange { error("reader must not poll") })
        assertTrue(SessionQueue("usb", Mode.TETHER).checkBufferChange { true })
    }

    private val device = DeviceDataset(0, setOf(0x101c, 0x1018, Op.INFO, Op.OBJECT, Op.DELETE), emptySet(),
        setOf(Fuji.MODE), "FUJIFILM", "X-T5", "", "")
    private val camera = CameraInfo("", "X-T5", "", "", device.operations, emptySet(),
        listOf(Store(FUJI_LIVE, "", null, null, live = true)), usbMode = 5, isFuji = true)

    private fun previewInfo(size: Int, storage: Int = FUJI_LIVE, format: Int = 0x3801, protection: Int = 0, tx: Int = 2) =
        header(2, Op.INFO, tx, 24) + little(ByteArray(12)).putInt(storage)
            .putShort(format.toShort()).putShort(protection.toShort()).putInt(size).array()

    // SOI, bounded APP segment, grayscale SOF0, SOS, scan data, EOI.
    private val jpeg = byteArrayOf(-1, -40, -1, -32, 0, 6, 0, 0, 0, 0,
        -1, -64, 0, 11, 8, 0, 2, 0, 2, 1, 1, 17, 0,
        -1, -38, 0, 8, 1, 1, 0, 0, 63, 0, 43, -1, -39)

    private fun Packets.frame(tx: Int, info: ByteArray = previewInfo(jpeg.size, tx = tx), bytes: ByteArray = jpeg) {
        received.addAll(listOf(info, ok(tx), header(2, Op.OBJECT, tx + 1, bytes.size + 12)))
        bytes.asList().chunked(512).forEach { received.add(it.toByteArray()) }
        received.add(ok(tx + 1))
    }

    @Test fun liveViewRequiresOptInExactIdentityModeStoreAndOperations() {
        val wire = Packets()
        for (choice in listOf(null, Consent(), Consent(true, true), Consent(previewCleanup = true))) {
            assertNull(PtpPipe(wire, choice) {}.xt5Viewfinder(XT5_TETHER_PID, device, camera))
        }
        val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
        assertNull(pipe.xt5Viewfinder(0x030f, device, camera))
        for (different in listOf(device.copy(model = "X-T50"), device.copy(manufacturer = "unknown"),
            device.copy(properties = emptySet())) + (device.operations - Op.DELETE).map { device.copy(operations = device.operations - it) }) {
            assertNull(pipe.xt5Viewfinder(XT5_TETHER_PID, different, camera))
        }
        for (different in listOf(camera.copy(usbMode = 6), camera.copy(usbMode = null),
            camera.copy(isFuji = false), camera.copy(stores = emptyList()),
            camera.copy(stores = listOf(Store(FUJI_STILLS, "", null, null, live = true))))) {
            assertNull(pipe.xt5Viewfinder(XT5_TETHER_PID, device, different))
        }
        assertNotNull(pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera))
        assertTrue(wire.sent.isEmpty())
    }

    @Test fun previewReadsOnlyReservedObjectAndStopsUsingStartTransaction() {
        val wire = Packets()
        wire.received.addAll(listOf(ok(0), ok(1)))
        wire.frame(2)
        wire.received.addAll(listOf(ok(4), header(3, 0x2019, 5), ok(6), ok(7)))
        val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
        pipe.open()
        val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
        assertArrayEquals(jpeg, source.read())
        assertNull(source.read())
        pipe.close()
        assertEquals(listOf("10000000010002100000000001000000", "1400000001001c10010000000000000000000000",
            "10000000010008100200000001000080", "10000000010009100300000001000080",
            "1400000001000b10040000000100008000000000", "10000000010008100500000001000080",
            "10000000010018100600000001000000", "0c0000000100031007000000"), wire.sent.map { it.asHex() })
    }

    @Test fun previewHandleCanAppearAfterCaptureStartAndAfterCleanup() {
        val wire = Packets()
        wire.received.addAll(listOf(ok(0), ok(1)))
        wire.frame(2)
        wire.received.add(ok(4))
        wire.received.add(header(3, 0x2009, 5))
        wire.frame(6)
        wire.received.add(ok(8))
        wire.received.addAll(listOf(ok(9), ok(10)))
        val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
        pipe.open()
        val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
        assertArrayEquals(jpeg, source.read())
        assertNull(source.read())
        assertTrue(source.previewCleanupActive)
        assertArrayEquals(jpeg, source.read())
        assertTrue(source.newObjectPerRead)
        assertTrue(pipe.close())
        assertEquals(2, wire.sent.count { little(it).getShort(6).toInt() == Op.DELETE })
    }

    @Test fun transientStopRefusalFallsBackToZeroParameterAndStops() {
        for (code in listOf(0xa001, 0xa002, 0x2019)) {
            val wire = Packets()
            wire.received.addAll(listOf(ok(0), ok(1)))
            wire.frame(2)
            wire.received.add(ok(4))
            wire.received.addAll(listOf(header(3, code, 5), ok(6), ok(7)))
            val pauses = mutableListOf<Long>()
            val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true), pause = pauses::add) {}
            pipe.open()
            val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
            assertArrayEquals(jpeg, source.read())
            source.stop()
            assertTrue("response $code", pauses.isEmpty())
            val stops = wire.sent.filter { little(it).getShort(6).toInt() == 0x1018 }
            assertEquals("response $code", listOf(1, 0), stops.map { little(it).getInt(12) })
            assertTrue("response $code", pipe.close())
            assertEquals("response $code", 2, wire.sent.count { little(it).getShort(6).toInt() == 0x1018 })
        }
    }

    @Test fun refusedPreviewStartStaysATransientPtpRefusalWithoutOwnedStop() {
        for (code in listOf(0xa001, 0xa002, 0x2019, 0x200f)) {
            val wire = Packets()
            wire.received.addAll(listOf(ok(0), header(3, code, 1), ok(2)))
            val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
            pipe.open()
            val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
            val failure = assertThrows(PtpRefused::class.java) { source.read() }
            assertEquals(0x101c, failure.operation)
            assertEquals(code, failure.response)
            assertTrue(wire.sent.none { little(it).getShort(6).toInt() == 0x1018 })
            assertTrue(pipe.close())
        }
    }

    @Test fun exhaustedTransientStopAllowsGuardedRecoveryStartAndCloseConfirmsSession() {
        val wire = Packets()
        wire.received.addAll(listOf(ok(0), ok(1)))
        wire.frame(2)
        wire.received.add(ok(4))
        for (tx in 5..8) {
            wire.received.add(header(3, if (tx % 2 == 0) 0xa002 else 0xa001, tx))
        }
        wire.received.add(ok(9))
        wire.frame(10)
        wire.received.add(ok(12))
        wire.received.addAll(listOf(ok(13), ok(14)))
        val pauses = mutableListOf<Long>()
        val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true), pause = pauses::add) {}
        pipe.open()
        val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
        assertArrayEquals(jpeg, source.read())
        source.stop()
        assertEquals(listOf(100L), pauses)
        val stops = wire.sent.filter { little(it).getShort(6).toInt() == 0x1018 }
        assertEquals(listOf(1, 0, 1, 0), stops.map { little(it).getInt(12) })
        assertEquals(1, wire.sent.count { little(it).getShort(6).toInt() == 0x101c })
        assertArrayEquals(jpeg, source.read())
        val starts = wire.sent.filter { little(it).getShort(6).toInt() == 0x101c }
        assertEquals(2, starts.size)
        assertEquals(9, little(starts.last()).getInt(8))
        assertEquals(0, little(starts.last()).getInt(12))
        assertEquals(0, little(starts.last()).getInt(16))
        source.stop()
        assertTrue(pipe.close())
        val allStops = wire.sent.filter { little(it).getShort(6).toInt() == 0x1018 }
        assertEquals(listOf(1, 0, 1, 0, 9), allStops.map { little(it).getInt(12) })
        assertEquals(1, wire.sent.count { little(it).getShort(6).toInt() == Op.CLOSE })
        assertEquals(listOf(100L), pauses)
    }

    @Test fun refusedPreviewCleanupKeepsFrameAndOnlyEverTargetsTheReservedHandle() {
        val wire = Packets()
        wire.received.addAll(listOf(ok(0), ok(1)))
        wire.frame(2)
        wire.received.add(header(3, 0x2008, 4))
        wire.frame(5)
        wire.frame(7)
        wire.received.addAll(listOf(ok(9), ok(10)))
        val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
        pipe.open()
        val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
        val states = mutableListOf<LiveFeed>()
        val monitor = LiveMonitor(source, states::add) {}
        assertTrue(monitor.tick(0, true, 0))
        assertArrayEquals(jpeg, states.last().jpeg)
        assertTrue(monitor.tick(1200, true, 0))
        assertFalse(monitor.tick(2501, true, 0))
        assertNull(states.last().jpeg)
        assertTrue(states.last().issue!!.contains("未刷新"))
        assertTrue(pipe.close())
        val deletes = wire.sent.filter { little(it).getShort(6).toInt() == Op.DELETE }
        assertEquals(1, deletes.size)
        for (sent in deletes) {
            assertEquals(FUJI_LIVE_HANDLE, little(sent).getInt(12))
            assertEquals(20, little(sent).getInt(0))
            assertEquals(0, little(sent).getInt(16))
        }
        val ops = wire.sent.map { little(it).getShort(6).toInt() }
        assertEquals(listOf(Op.OPEN, 0x101c, Op.INFO, Op.OBJECT, Op.DELETE, Op.INFO, Op.OBJECT,
            Op.INFO, Op.OBJECT, 0x1018, Op.CLOSE), ops)
    }

    @Test fun noCleanupWithoutFreshConsentSupportedOperationAndUnprotectedJpeg() {
        for (case in 0..4) {
            val wire = Packets()
            val consent = Consent(monitor = true, previewCleanup = case != 0)
            if (case == 1) PtpPipe(wire, consent) {}
            val d = if (case == 2) device.copy(operations = device.operations - Op.DELETE) else device
            val pipe = PtpPipe(wire, consent) {}
            wire.received.addAll(listOf(ok(0), ok(1)))
            wire.frame(2, previewInfo(jpeg.size, protection = if (case == 3) 1 else 0,
                format = if (case == 4) 0x3000 else 0x3801))
            wire.received.addAll(listOf(ok(4), ok(5)))
            pipe.open()
            val source = pipe.xt5Viewfinder(XT5_TETHER_PID, d, camera)!!
            assertArrayEquals(jpeg, source.read())
            assertFalse(source.newObjectPerRead)
            assertTrue(pipe.close())
            assertTrue(wire.sent.none { little(it).getShort(6).toInt() == Op.DELETE })
        }
    }

    @Test fun previewRequiresBoundedJpegSegmentsAndMatchingStoreThroughout() {
        assertTrue(validPreview(jpeg))
        assertFalse(validPreview(byteArrayOf(-1, -40, 0, 0, -1, -39)))
        for (length in 0..30) assertFalse(validPreview(jpeg.copyOf(length) + byteArrayOf(-1, -39)))
        val wire = Packets()
        wire.received.addAll(listOf(ok(0), ok(1)))
        val bytes = jpeg.copyOf().also { it[4] = -1; it[5] = -1 }
        wire.frame(2, bytes = bytes)
        wire.received.addAll(listOf(ok(4), ok(5)))
        val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
        pipe.open()
        var info = camera
        val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, info) { info }!!
        assertThrows(LinkError::class.java) { source.read() }
        info = info.copy(stores = emptyList())
        assertThrows(LinkError::class.java) { source.read() }
        assertTrue(pipe.close())
        assertTrue(wire.sent.none { little(it).getShort(6).toInt() == Op.DELETE })
    }

    @Test fun acknowledgedReleaseExtendsStaticSceneAndCloseReportsRefusal() {
        val wire = Packets()
        wire.received.addAll(listOf(ok(0), ok(1)))
        wire.frame(2)
        wire.received.add(ok(4))
        wire.frame(5)
        wire.received.addAll(listOf(ok(7), ok(8), header(3, 0x2019, 9)))
        val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
        pipe.open()
        val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
        assertArrayEquals(jpeg, source.read())
        assertFalse(source.newObjectPerRead)
        assertArrayEquals(jpeg, source.read())
        assertTrue(source.newObjectPerRead)
        assertFalse(pipe.close())
    }

    @Test fun previewRejectsUnexpectedStoreFolderLengthAndCorruptImage() {
        for (response in listOf(previewInfo(4, FUJI_STILLS), previewInfo(4, format = 0x3001),
            previewInfo(3), previewInfo(MAX_THUMB + 1), previewInfo(-1), previewInfo(4))) {
            val wire = Packets()
            val corrupt = response.contentEquals(previewInfo(4))
            wire.received.addAll(listOf(ok(0), ok(1), response, ok(2)))
            if (corrupt) wire.received.addAll(listOf(header(2, Op.OBJECT, 3, 16) + ByteArray(4), ok(3)))
            val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
            pipe.open()
            val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
            assertThrows(LinkError::class.java) { source.read() }
            assertEquals(if (corrupt) 4 else 3, wire.sent.size)
            assertTrue(wire.sent.none { little(it).getShort(6).toInt() == Op.DELETE })
        }
    }

    @Test fun refusedOrLostPreviewStartNeverSendsAnUnownedStopOrDeletes() {
        for (lost in listOf(true, false)) {
            val wire = Packets()
            wire.received.add(ok(0))
            if (!lost) wire.received.addAll(listOf(header(3, 0x200f, 1), ok(2)))
            val pipe = PtpPipe(wire, Consent(monitor = true, previewCleanup = true)) {}
            pipe.open()
            val source = pipe.xt5Viewfinder(XT5_TETHER_PID, device, camera)!!
            assertThrows(LinkError::class.java) { source.read() }
            source.stop()
            pipe.close()
            val ops = wire.sent.map { little(it).getShort(6).toInt() }
            assertEquals(if (lost) listOf(Op.OPEN, 0x101c) else listOf(Op.OPEN, 0x101c, Op.CLOSE), ops)
        }
    }

    @Test fun newPreviewObjectCountsAsFreshFrameEvenWithIdenticalBytes() {
        val states = mutableListOf<LiveFeed>()
        val source = object : LiveSource {
            override val newObjectPerRead = true
            override fun read(): ByteArray = byteArrayOf(7)
            override fun stop() {}
        }
        val monitor = LiveMonitor(source, states::add) {}
        var t = 0L
        assertTrue(monitor.tick(t, true, 0))
        while (t < 12_000) {
            t += 100
            assertTrue(monitor.tick(t, true, 0))
        }
        assertTrue(states.none { it.issue != null })
        assertTrue(states.count { it.jpeg != null } > 20)
    }

    @Test fun stalePreviewClearsAndRequiresUserRetryWhileNewFramesExtendDeadline() {
        var stops = 0
        var reads = 0
        var frame = 1
        val source = object : LiveSource {
            override fun read(): ByteArray { reads++; return byteArrayOf(frame.toByte()) }
            override fun stop() { stops++ }
        }
        val states = mutableListOf<LiveFeed>()
        val monitor = LiveMonitor(source, states::add) {}
        assertFalse(monitor.tick(0, false, 0))
        assertTrue(monitor.tick(10, true, 0))
        assertTrue(monitor.tick(15, true, 0))
        assertEquals(1, reads)
        frame++
        assertTrue(monitor.tick(2400, true, 0))
        assertTrue(monitor.tick(2600, true, 0))
        assertFalse(monitor.tick(4901, true, 0))
        assertEquals(1, stops)
        assertNull(states.last().jpeg)
        assertTrue(states.last().issue!!.contains("未刷新"))
        assertTrue(states.last().issue!!.contains("清理"))
        assertFalse(monitor.tick(6000, true, 0))
        assertTrue(monitor.tick(6200, true, 1))
        assertNotNull(states.last().jpeg)
        assertFalse(monitor.tick(6300, false, 1))
        assertEquals(LiveFeed(), states.last())
        assertEquals(2, stops)
    }

    @Test fun busyOpenCaptureYieldsAndRecoversButNeverLoopsOrRetriesDenial() {
        for (code in listOf(0x2019, 0xa001, 0xa002)) {
            var reads = 0
            var refusal: Int? = code
            val states = mutableListOf<LiveFeed>()
            val monitor = LiveMonitor(object : LiveSource {
                override fun read(): ByteArray {
                    reads++
                    refusal?.let { throw PtpRefused(0x101c, it) }
                    return byteArrayOf(1)
                }
                override fun stop() {}
            }, states::add) {}
            assertTrue(monitor.tick(0, true, 0))
            assertTrue(monitor.tick(249, true, 0))
            assertEquals("start $code", 1, reads)
            refusal = null
            assertTrue(monitor.tick(250, true, 0))
            assertNotNull("start $code", states.last().jpeg)
            monitor.suspendPreview()
            refusal = code
            assertTrue(monitor.tick(300, true, 0))
            assertFalse("deadline $code", monitor.tick(2800, true, 0))
            assertNotNull("deadline $code", states.last().issue)
            assertFalse(monitor.tick(3000, true, 0))
            refusal = 0x200f
            assertFalse(monitor.tick(3100, true, 1))
            assertFalse(monitor.tick(3400, true, 1))
            assertEquals("denial $code", 5, reads)
        }
    }

    @Test fun failedStopNeedsStopConfirmationOnRetryBeforeStartingPreview() {
        val states = mutableListOf<LiveFeed>()
        var allowStop = false
        var reads = 0
        var stops = 0
        val monitor = LiveMonitor(object : LiveSource {
            override fun read(): ByteArray {
                reads++
                return byteArrayOf(1)
            }
            override fun stop() {
                stops++
                if (!allowStop) throw PtpRefused(0x1018, 0xa001)
            }
        }, states::add) {}
        assertTrue(monitor.tick(0, true, 0))
        assertNotNull(states.last().jpeg)
        assertFalse(monitor.tick(2600, true, 0))
        assertTrue(states.last().retryable)
        assertTrue(states.last().issue!!.contains("未确认"))
        assertFalse(monitor.tick(2700, true, 0))
        assertEquals(1, stops)
        assertFalse(monitor.tick(2800, true, 1))
        assertEquals(2, stops)
        assertEquals(2, reads)
        allowStop = true
        assertTrue(monitor.tick(2900, true, 2))
        assertEquals(3, stops)
        assertEquals(3, reads)
        assertNotNull(states.last().jpeg)
        assertNull(states.last().issue)
    }

    @Test fun cleanupEnabledPreviewKeepsGenericStaleMessage() {
        val states = mutableListOf<LiveFeed>()
        val monitor = LiveMonitor(object : LiveSource {
            override val previewCleanupActive = true
            override fun read(): ByteArray = byteArrayOf(7)
            override fun stop() {}
        }, states::add) {}
        assertTrue(monitor.tick(10, true, 0))
        assertFalse(monitor.tick(2600, true, 0))
        assertNull(states.last().jpeg)
        assertEquals(tr(R.string.live_stale_cleared), states.last().issue)
    }

    @Test fun noFramesAndUnconfirmedStopCannotStartAnotherPreview() {
        val states = mutableListOf<LiveFeed>()
        var reads = 0
        var stops = 0
        val monitor = LiveMonitor(object : LiveSource {
            override fun read(): ByteArray? { reads++; return null }
            override fun stop() { stops++; throw PtpRefused(0x1018, 0x200f) }
        }, states::add) {}
        assertTrue(monitor.tick(0, true, 0))
        assertFalse(monitor.tick(2500, true, 0))
        assertTrue(states.any { it.issue?.contains("未提供") == true })
        assertTrue(states.last().retryable)
        assertFalse(monitor.tick(3600, true, 1))
        assertEquals(2, reads)
        assertEquals(2, stops)
        assertTrue(states.last().retryable)
    }
}
