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
        assertThrows(IllegalArgumentException::class.java) { pipe.data(Op.SET_PROP, Fuji.MEDIA, 4) }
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
        val allowed = setOf(1, 2, 3, 4)
        assertTrue(PtpData(d.array()).writableEnum(Fuji.MEDIA, 4, allowed))
        assertFalse(PtpData(d.array()).writableEnum(Fuji.MEDIA, 1, allowed))
        assertFalse(PtpData(d.array().copyOf(19)).writableEnum(Fuji.MEDIA, 4, allowed))
        assertFalse(PtpData(d.array() + 0).writableEnum(Fuji.MEDIA, 4, allowed))
        d.put(4, 0)
        assertFalse(PtpData(d.array()).writableEnum(Fuji.MEDIA, 4, allowed))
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

    private val settingsDevice get() = device.copy(operations = device.operations +
        setOf(Op.PROP_DESC, Op.PROP, Op.SET_PROP), properties = setOf(Fuji.MODE, Fuji.PRIORITY, Fuji.MEDIA))

    private fun descriptor(code: Int, current: Int, count: Int = 4) =
        little(ByteArray(12 + 2 * count)).apply {
            putShort(code.toShort()).putShort(4).put(1).putShort(count.toShort())
            putShort(current.toShort()).put(2).putShort(count.toShort())
            for (i in 1..count) putShort(i.toShort())
        }.array()

    private fun Packets.prop(tx: Int, value: Int) = dataset(Op.PROP, tx, byteArrayOf(value.toByte(), 0))
    private fun Packets.writes() = sent.filter { little(it).getShort(6).toInt() == Op.SET_PROP }
    private fun Packets.openSettings(choice: Consent?, trace: (String) -> Unit = {}): PtpPipe {
        received.add(ok(0))
        return PtpPipe(this, choice, trace = trace).also { it.open() }
    }
    private fun PtpPipe.configure(before: Int?, priority: Int = 1) =
        applyXt5Preferences(XT5_TETHER_PID, settingsDevice, camera.copy(mediaRecord = before, priority = priority)) { true }

    @Test fun phoneAndCardRequestsOneAndPhoneOnlyRequestsFourWithExactReadback() {
        for ((target, wanted) in listOf(RecordingTarget.PHONE_AND_CARD to 1, RecordingTarget.PHONE_ONLY to 4)) {
            for (before in 1..4) {
                val w = Packets()
                val log = mutableListOf<String>()
                val pipe = w.openSettings(Consent(target), log::add)
                if (before != wanted) {
                    w.dataset(Op.PROP_DESC, 1, descriptor(Fuji.MEDIA, before))
                    w.prop(2, 5)
                    w.prop(3, before)
                    w.received.add(ok(4))
                    w.prop(5, wanted)
                }
                pipe.configure(before)
                assertTrue(w.received.isEmpty())
                assertTrue(w.deletes().isEmpty())
                assertNull(pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera))
                if (before == wanted) {
                    assertEquals(1, w.sent.size)
                } else {
                    assertEquals(listOf("1000000001001610040000000cd20000", "0e00000002001610040000000${wanted}00"),
                        w.writes().map { it.asHex() })
                    assertEquals("1000000001001510050000000cd20000", w.sent.last().asHex())
                    assertTrue(log.last().contains("0x1015") && log.last().endsWith("$wanted"))
                    assertFalse(log.any { it.contains("→ ${5 - wanted}") })
                }
                assertThrows(ModeError::class.java) { pipe.configure(before) }
            }
        }
    }

    @Test fun validatesBothOptionsBeforeAnyWriteAndChangesPriorityBeforePhoneOnly() {
        for (valid in listOf(false, true)) {
            val w = Packets()
            val pipe = w.openSettings(Consent(RecordingTarget.PHONE_ONLY, cameraPriority = true))
            w.dataset(Op.PROP_DESC, 1, descriptor(Fuji.PRIORITY, 2, 2))
            w.dataset(Op.PROP_DESC, 2, descriptor(Fuji.MEDIA, 1, if (valid) 4 else 3))
            if (!valid) {
                assertThrows(ModeError::class.java) { pipe.configure(1, 2) }
                assertTrue(w.writes().isEmpty())
                continue
            }
            w.prop(3, 5)
            w.prop(4, 2)
            w.received.add(ok(5))
            w.prop(6, 1)
            w.prop(7, 5)
            w.prop(8, 1)
            w.received.add(ok(9))
            w.prop(10, 4)
            pipe.configure(1, 2)
            assertEquals(listOf("10000000010016100500000007d20000", "0e00000002001610050000000100",
                "1000000001001610090000000cd20000", "0e00000002001610090000000400"),
                w.writes().map { it.asHex() })
            assertTrue(w.received.isEmpty())
        }
    }

    @Test fun noPropertyWriteInReaderOrDefaultTetherSession() {
        for (choice in listOf(null, Consent(), Consent(monitor = true),
                Consent(monitor = true, previewCleanup = true, releaseStills = true))) {
            val w = Packets()
            val pipe = w.openSettings(choice)
            assertThrows(ModeError::class.java) { pipe.configure(1) }
            assertEquals(1, w.sent.size)
        }
    }

    @Test fun cameraPriorityAloneCannotChangeSdRecording() {
        val w = Packets()
        val pipe = w.openSettings(Consent(cameraPriority = true))
        w.dataset(Op.PROP_DESC, 1, descriptor(Fuji.PRIORITY, 2, 2))
        w.prop(2, 5)
        w.prop(3, 2)
        w.received.add(ok(4))
        w.prop(5, 1)
        pipe.configure(null, 2)
        assertEquals(listOf("10000000010016100400000007d20000", "0e00000002001610040000000100"),
            w.writes().map { it.asHex() })
    }

    @Test fun phoneOnlyRefusesUnconfirmedIdentityOrCapabilities() {
        fun reject(pid: Int = XT5_TETHER_PID, d: DeviceDataset = settingsDevice,
                   c: CameraInfo = camera.copy(mediaRecord = 1)) {
            val w = Packets()
            val pipe = w.openSettings(Consent(RecordingTarget.PHONE_ONLY))
            assertThrows(ModeError::class.java) { pipe.applyXt5Preferences(pid, d, c) { true } }
            assertEquals(1, w.sent.size)
        }
        reject(pid = 0x1234)
        reject(d = settingsDevice.copy(manufacturer = "other"))
        reject(d = settingsDevice.copy(model = "X-T4"))
        reject(c = camera.copy(isFuji = false, mediaRecord = 1))
        reject(c = camera.copy(usbMode = 6, mediaRecord = 1))
        for (value in listOf(null, 0, 5)) reject(c = camera.copy(mediaRecord = value))
        for (prop in listOf(Fuji.MODE, Fuji.MEDIA)) reject(d = settingsDevice.copy(properties = settingsDevice.properties - prop))
        for (op in listOf(Op.PROP_DESC, Op.PROP, Op.SET_PROP))
            reject(d = settingsDevice.copy(operations = settingsDevice.operations - op))
    }

    @Test fun phoneOnlyStopsBeforeWriteIfTheModeValueDescriptorOrSessionChanges() {
        for (scenario in listOf("readonly", "type", "code", "stale", "enum", "truncated", "mode", "value", "stop")) {
            val w = Packets()
            val pipe = w.openSettings(Consent(RecordingTarget.PHONE_ONLY))
            val desc = descriptor(Fuji.MEDIA, 1)
            when (scenario) {
                "readonly" -> desc[4] = 0
                "type" -> desc[2] = 6
                "code" -> desc[0] = 7
                "stale" -> desc[7] = 3
                "enum" -> desc[18] = 3
            }
            w.dataset(Op.PROP_DESC, 1, if (scenario == "truncated") desc.copyOf(7) else desc)
            w.prop(2, if (scenario == "mode") 6 else 5)
            w.prop(3, if (scenario == "value") 3 else 1)
            assertThrows(ModeError::class.java) {
                pipe.applyXt5Preferences(XT5_TETHER_PID, settingsDevice, camera.copy(mediaRecord = 1)) {
                    scenario != "stop" || w.sent.size == 1
                }
            }
            assertTrue(scenario, w.writes().isEmpty())
        }
    }

    @Test fun lostReplyNeverReplaysPreferenceEvenAcrossReconnect() {
        for (target in listOf(RecordingTarget.PHONE_ONLY, RecordingTarget.PHONE_AND_CARD)) {
            for (scenario in listOf("lost", "refused", "wrong", "invalid")) {
                val consent = Consent(target)
                val w = Packets()
                val pipe = w.openSettings(consent)
                w.dataset(Op.PROP_DESC, 1, descriptor(Fuji.MEDIA, 3))
                w.prop(2, 5)
                w.prop(3, 3)
                when (scenario) {
                    "refused" -> w.received.add(header(3, 0x2019, 4))
                    "wrong" -> { w.received.add(ok(4)); w.prop(5, 3) }
                    "invalid" -> { w.received.add(ok(4)); w.dataset(Op.PROP, 5, byteArrayOf(target.mediaRecord!!.toByte())) }
                }
                val error = assertThrows(LinkError::class.java) { pipe.configure(3) }
                assertEquals(scenario == "lost", error is TransportLost)
                assertThrows(ModeError::class.java) { pipe.configure(3) }
                val again = w.openSettings(consent)
                assertThrows(ModeError::class.java) { again.configure(3) }
                assertEquals(2, w.writes().size)
                assertTrue(w.deletes().isEmpty())
            }
        }
    }

    @Test fun reopenChecksRequestedValuesWithoutIssuingAnotherWrite() {
        val info = CameraInfo("c", "X-T5", "", "", emptySet(), emptySet(), emptyList(),
            mediaRecord = 1, priority = 1)
        for (reopened in listOf(false, true)) {
            for (target in RecordingTarget.entries) {
                val consent = Consent(target, cameraPriority = true)
                for (actual in listOf(null, 1, 2, 3, 4)) {
                    val snapshot = info.copy(mediaRecord = actual)
                    if (target == RecordingTarget.UNCHANGED || target.mediaRecord == actual)
                        consent.verifySettings(snapshot, reopened)
                    else assertThrows(ModeError::class.java) { consent.verifySettings(snapshot, reopened) }
                }
                assertThrows(ModeError::class.java) { consent.verifySettings(info.copy(priority = null), reopened) }
            }
            Consent().verifySettings(info.copy(mediaRecord = 4, priority = 2), reopened)
        }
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

    private val stillDevice = device.copy(operations = device.operations + setOf(Op.HANDLES, Op.STORE_INFO, Op.PROP))
    private fun ptpText(s: String) = byteArrayOf((s.length + 1).toByte()) + (s + "\u0000").toByteArray(Charsets.UTF_16LE)
    private fun storeInfo(type: Int = 3, access: Int = 2, name: String = "Still") =
        little(ByteArray(26)).putShort(type.toShort()).putShort(2).putShort(access.toShort()).array() + ptpText(name)
    private val ram = PtpData(storeInfo()).store(FUJI_STILLS, true)
    private val stillCamera = camera.copy(identity = "body", operations = stillDevice.operations,
        stores = listOf(ram) + camera.stores)
    private val still = RemotePhoto("body", FUJI_STILLS, 7, 0, "DSCF0001.jpg", 3240, 0, 0, 0x3801, 80, 60, 0)
    private fun objectInfo(photo: RemotePhoto = still, protection: Int = 0, association: Int = 0) =
        little(ByteArray(52)).apply {
            putInt(photo.storage).putShort(photo.format.toShort()).putShort(protection.toShort()).putInt(photo.bytes.toInt())
            position(26)
            putInt(photo.width).putInt(photo.height).putInt(24).putInt(photo.parent).putShort(association.toShort())
        }.array() + ptpText(photo.name) + ByteArray(3)

    private fun Packets.dataset(op: Int, tx: Int, payload: ByteArray) {
        received.addAll(listOf(header(2, op, tx, 12 + payload.size) + payload, ok(tx)))
    }
    private fun Packets.handles(tx: Int, vararg handles: Int) {
        dataset(Op.HANDLES, tx, little(ByteArray(4 + handles.size * 4)).apply {
            putInt(handles.size)
            handles.forEach { putInt(it) }
        }.array())
    }
    private fun Packets.preflight(tx: Int = 1, mode: Int = 5, store: ByteArray = storeInfo(),
                                  handles: IntArray = intArrayOf(7), obj: ByteArray = objectInfo()) {
        dataset(Op.PROP, tx, byteArrayOf(mode.toByte(), 0))
        dataset(Op.STORE_INFO, tx + 1, store)
        handles(tx + 2, *handles)
        dataset(Op.INFO, tx + 3, obj)
    }
    private fun Packets.deletes() = sent.filter { little(it).getShort(6).toInt() == Op.DELETE }

    @Test fun aChangedOrUnknownRecordingDestinationBlocksRamReleaseWithoutRewritingTheCamera() {
        val d = stillDevice.copy(properties = stillDevice.properties + Fuji.MEDIA)
        for (target in listOf(RecordingTarget.PHONE_AND_CARD, RecordingTarget.PHONE_ONLY)) {
            val expected = target.mediaRecord!!
            val info = stillCamera.copy(mediaRecord = expected)
            for (actual in listOf(5 - expected, null)) {
                val w = Packets()
                val pipe = w.openSettings(Consent(target, releaseStills = true))
                assertNull(pipe.xt5StillRelease(XT5_TETHER_PID, d, info))
                pipe.configure(expected)
                assertNull(pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, info))
                assertNull(pipe.xt5StillRelease(XT5_TETHER_PID, d, info.copy(mediaRecord = actual)))
                val release = checkNotNull(pipe.xt5StillRelease(XT5_TETHER_PID, d, info))
                w.prop(1, 5)
                w.dataset(Op.STORE_INFO, 2, storeInfo())
                if (actual == null) w.dataset(Op.PROP, 3, byteArrayOf()) else w.prop(3, actual)
                val failure = assertThrows(LinkError::class.java) { release.release(still) { true } }
                assertEquals(if (actual == null) tr(R.string.usb_cannot_confirm_property, Fuji.MEDIA.hex())
                    else tr(R.string.usb_requested_setting_not_kept), failure.detail)
                assertTrue(w.writes().isEmpty())
                assertTrue(w.deletes().isEmpty())
            }
        }
    }

    @Test fun stillPermissionIsIndependentSingleSessionAndRequiresFixedRamAndExactXt5() {
        val wire = Packets()
        val consent = Consent(releaseStills = true)
        val pipe = PtpPipe(wire, consent) {}
        fun bind(p: PtpPipe = pipe, id: Int = XT5_TETHER_PID, d: DeviceDataset = stillDevice, c: CameraInfo = stillCamera) =
            p.xt5StillRelease(id, d, c)
        assertNotNull(bind())
        assertNull(pipe.xt5Viewfinder(XT5_TETHER_PID, stillDevice, stillCamera))
        for (other in listOf(consent, null, Consent(), Consent(monitor = true, previewCleanup = true)))
            assertNull(bind(PtpPipe(wire, other) {}))
        assertNull(bind(id = 0x1234))
        assertNull(bind(d = stillDevice.copy(manufacturer = "other")))
        assertNull(bind(d = stillDevice.copy(model = "X-T4")))
        assertNull(bind(d = stillDevice.copy(properties = emptySet())))
        for (op in listOf(Op.PROP, Op.INFO, Op.OBJECT, Op.HANDLES, Op.STORE_INFO, Op.DELETE))
            assertNull(bind(d = stillDevice.copy(operations = stillDevice.operations - op)))
        assertNull(bind(c = stillCamera.copy(usbMode = null)))
        assertNull(bind(c = stillCamera.copy(isFuji = false)))
        assertNull(bind(c = stillCamera.copy(stores = listOf(ram.copy(confirmedStillRam = false)))))
        assertNull(bind(c = stillCamera.copy(stores = listOf(ram, Store(3, "Card", null, null)))))
        assertTrue(wire.sent.isEmpty())
    }

    @Test fun stillReleaseChecksCurrentRamListAndObjectThenTargetsOneHandleWithoutPreview() {
        for (p in listOf(still, still.copy(format = 0xb103, name = "DSCF0001.RAF"),
            still.copy(format = 0x3812, name = "DSCF0001.HIF"))) {
            val wire = Packets()
            wire.received.add(ok(0))
            wire.preflight(obj = objectInfo(p))
            wire.received.addAll(listOf(ok(5), ok(6)))
            val pipe = PtpPipe(wire, Consent(releaseStills = true)) {}
            pipe.open()
            val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera)!!
            assertTrue(release.release(p) { true })
            assertTrue(pipe.close())
            assertFalse(release.release(p) { true })
            assertEquals(listOf(Op.OPEN, Op.PROP, Op.STORE_INFO, Op.HANDLES, Op.INFO, Op.DELETE, Op.CLOSE),
                wire.sent.map { little(it).getShort(6).toInt() })
            assertEquals(Fuji.MODE, little(wire.sent[1]).getInt(12))
            assertEquals(FUJI_STILLS, little(wire.sent[2]).getInt(12))
            assertEquals(FUJI_STILLS, little(wire.sent[3]).getInt(12))
            assertEquals("1400000001000b10050000000700000000000000", wire.deletes().single().asHex())
        }
    }

    @Test fun fujiStillObjectFormatsCanCarryNonzeroAssociationType() {
        // Fuji USB traces: offset 42 of ObjectInfo is nonzero even on individual images.
        // Build the fixed part by offsets independent of the usual test dataset writer.
        for ((format, ext, association) in listOf(Triple(0x3801, "JPG", 7),
            Triple(0xb103, "RAF", 1), Triple(0x3812, "HIF", 1))) {
            val p = still.copy(name = "TEST.$ext", format = format, width = 0, height = 0, thumbBytes = 1024)
            val info = little(ByteArray(52)).apply {
                putInt(0, FUJI_STILLS)
                putShort(4, format.toShort())
                putInt(8, p.bytes.toInt())
                putShort(12, format.toShort())
                putInt(14, 1024)
                putShort(42, association.toShort())
            }.array() + ptpText(p.name) + ByteArray(3)
            val wire = Packets()
            wire.received.add(ok(0))
            wire.preflight(obj = info)
            wire.received.add(ok(5))
            val messages = mutableListOf<String>()
            val pipe = PtpPipe(wire, Consent(releaseStills = true)) { messages.add(it) }
            pipe.open()
            val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera)!!
            assertEquals(p, PtpData(info).photo("body", p.handle))
            assertTrue(release.release(p) { true })
            assertEquals("1400000001000b10050000000700000000000000", wire.deletes().single().asHex())
            assertTrue(messages.any { "AssociationType=${association.hex()}" in it && "ProtectionStatus=0x0000" in it })
            assertFalse(messages.any { p.name in it })
        }
    }

    @Test fun unsafeOrStaleStillTargetsCannotReachDeleteEvenWithConsent() {
        val wire = Packets()
        wire.received.add(ok(0))
        val pipe = PtpPipe(wire, Consent(releaseStills = true)) {}
        pipe.open()
        var info = stillCamera
        val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera) { info }!!
        for (p in listOf(still.copy(camera = "other"), still.copy(storage = 3), still.copy(storage = FUJI_LIVE),
            still.copy(handle = FUJI_LIVE_HANDLE), still.copy(handle = -1), still.copy(handle = 0),
            still.copy(format = 0x3001), still.copy(name = "a.MOV"), still.copy(name = "a.RAF"), still.copy(bytes = 0)))
            assertFalse(release.release(p) { true })
        info = stillCamera.copy(identity = "other")
        assertFalse(release.release(still) { true })
        assertEquals(1, wire.sent.size)
        info = stillCamera
        wire.preflight()
        assertFalse(release.release(still) { wire.sent.size < 5 })
        assertTrue(wire.deletes().isEmpty())
    }

    @Test fun releaseNeverTrustsCachedStorageOrUnverifiedObjectMetadata() {
        val mixed = little(ByteArray(12)).putInt(2).putInt(FUJI_LIVE_HANDLE).putInt(7).array()
        assertArrayEquals(intArrayOf(7), PtpData(mixed).stillHandles(allowLiveInScan = true))
        assertThrows(LinkError::class.java) { PtpData(mixed).stillHandles() }
        assertThrows(LinkError::class.java) { PtpData(mixed + 0.toByte()).stillHandles(allowLiveInScan = true) }
        val invalid = listOf<Packets.() -> Unit>(
            { preflight(mode = 6) }, { preflight(store = storeInfo(type = 4)) },
            { preflight(store = storeInfo(type = 1)) }, { preflight(store = storeInfo(access = 1)) },
            { preflight(store = storeInfo(name = "Live")) }, { preflight(store = storeInfo(name = "")) },
            { preflight(handles = intArrayOf(8)) }, { preflight(handles = intArrayOf(7, 7)) },
            { preflight(handles = intArrayOf(7, -1)) }, { preflight(handles = intArrayOf(7, FUJI_LIVE_HANDLE)) },
            { preflight(obj = objectInfo(protection = 1)) }, { preflight(obj = objectInfo(protection = 1, association = 7)) },
            { preflight(obj = objectInfo(still.copy(format = 0x3001), association = 1)) },
            { preflight(obj = objectInfo(still.copy(format = 0x3001), association = 0)) },
            { preflight(obj = objectInfo(still.copy(storage = 3))) },
            { preflight(obj = objectInfo(still.copy(bytes = 123))) },
            { preflight(obj = objectInfo(still.copy(name = "OTHER.jpg"))) },
            { preflight(obj = objectInfo(still.copy(width = 98))) }, { preflight(obj = ByteArray(11)) })
        for (setup in invalid) {
            val wire = Packets()
            wire.received.add(ok(0))
            wire.setup()
            val pipe = PtpPipe(wire, Consent(releaseStills = true)) {}
            pipe.open()
            val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera)!!
            try { assertFalse(release.release(still) { true }) } catch (e: LinkError) { assertFalse(e is TransportLost) }
            assertTrue(wire.deletes().isEmpty())
        }
    }

    @Test fun releaseWillNotSkipAnOlderEntryEvenIfTheCandidateAndItsPayloadAreValid() {
        for (handles in listOf(intArrayOf(9, 7), intArrayOf(7, 9))) {
            val wire = Packets()
            wire.received.add(ok(0))
            wire.preflight(handles = handles, obj = objectInfo(association = 7))
            wire.received.add(ok(5))
            val pipe = PtpPipe(wire, Consent(releaseStills = true)) {}
            pipe.open()
            val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera)!!
            if (handles.first() == 7) {
                assertTrue(release.release(still) { true })
                assertEquals(7, little(wire.deletes().single()).getInt(12))
            } else {
                val ex = assertThrows(LinkError::class.java) { release.release(still) { true } }
                assertEquals(tr(R.string.still_not_first), ex.detail)
                assertTrue(wire.deletes().isEmpty())
            }
        }
    }

    @Test fun busyReadMayRetryButRefusedOrLostStillReleaseIsNeverRepeated() {
        for (response in listOf(0x2019, 0x200f, null)) {
            val wire = Packets()
            wire.received.addAll(listOf(ok(0), header(3, 0xa002, 1)))
            wire.preflight(tx = 2)
            if (response != null) wire.received.add(header(3, response, 6))
            val pauses = mutableListOf<Long>()
            val pipe = PtpPipe(wire, Consent(releaseStills = true), { pauses.add(it) }) {}
            pipe.open()
            val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera)!!
            val error = assertThrows(LinkError::class.java) { release.release(still) { true } }
            assertEquals(response == null, error is TransportLost)
            assertFalse(release.release(still) { true })
            assertEquals(listOf(80L), pauses)
            assertEquals(1, wire.deletes().size)
            assertEquals(7, wire.sent.size)
        }
    }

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

    @Test fun xt5ShutterStopRefusalsThenVerifiedStillReleaseAndLiveRestartUseSeparateTargets() {
        val wire = Packets()
        wire.received.addAll(listOf(ok(0), ok(1)))
        wire.frame(2)
        wire.received.add(ok(4))
        wire.handles(5, still.handle)
        wire.received.add(header(3, 0xa002, 6))
        wire.handles(7, still.handle)
        wire.preflight(tx = 8)
        wire.received.addAll(listOf(ok(12), header(3, 0xa002, 13), ok(14)))
        wire.frame(15)
        wire.received.addAll(listOf(ok(17), ok(18), ok(19)))
        val grant = Consent(monitor = true, previewCleanup = true, releaseStills = true)
        val pipe = PtpPipe(wire, grant, pause = {}) {}
        pipe.open()
        val source = pipe.xt5Viewfinder(XT5_TETHER_PID, stillDevice, stillCamera)!!
        val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera)!!
        val frames = mutableListOf<LiveFeed>()
        val monitor = LiveMonitor(source, frames::add) {}
        assertTrue(monitor.tick(0, true, 0))
        assertArrayEquals(jpeg, frames.last().jpeg)
        assertFalse(release.release(still) { true })
        monitor.suspendPreview(still)
        assertNull(frames.last().jpeg)
        assertEquals("10000000010018100600000001000080", wire.sent[6].asHex())
        assertEquals("180000000100071007000000ffffffff0000000000000000", wire.sent[7].asHex())
        assertTrue(release.release(still) { true })
        assertEquals(FUJI_STILLS, little(wire.sent[10]).getInt(12))
        monitor.afterCapture()
        assertTrue(monitor.tick(1000, true, 0))
        assertNull(frames.last().jpeg)
        assertTrue(monitor.tick(1400, true, 0))
        assertArrayEquals(jpeg, frames.last().jpeg)
        assertTrue(pipe.close())
        assertTrue(wire.received.isEmpty())
        assertEquals(listOf(FUJI_LIVE_HANDLE, still.handle, FUJI_LIVE_HANDLE),
            wire.deletes().map { little(it).getInt(12) })
        assertTrue(wire.deletes().all { little(it).getInt(16) == 0 })
    }

    @Test fun shutterStopUsesLiveHandleWithoutGrantingEitherCleanupAndOrdinaryStopsKeepTransactionId() {
        for (p in listOf(still, still.copy(storage = 3), still.copy(camera = "other"), still.copy(handle = -1))) {
            val wire = Packets()
            wire.received.addAll(listOf(ok(0), ok(1)))
            wire.frame(2)
            wire.received.addAll(listOf(ok(4), ok(5)))
            val pipe = PtpPipe(wire, Consent(monitor = true)) {}
            pipe.open()
            val source = pipe.xt5Viewfinder(XT5_TETHER_PID, stillDevice, stillCamera)!!
            assertArrayEquals(jpeg, source.read())
            source.stopForCapture(p)
            assertTrue(pipe.close())
            assertEquals(if (p == still) FUJI_LIVE_HANDLE else 1, little(wire.sent[4]).getInt(12))
            assertTrue(wire.deletes().isEmpty())
        }
    }

    @Test fun a002WithoutExactCaptureOrWithLiveStillListedUsesStandardStopFallback() {
        for (ids in listOf(intArrayOf(), intArrayOf(8), intArrayOf(7, FUJI_LIVE_HANDLE),
            intArrayOf(7, 7), intArrayOf(7, 0), intArrayOf(7, -1), null)) {
            val wire = Packets()
            wire.received.addAll(listOf(ok(0), ok(1)))
            wire.frame(2)
            wire.received.add(header(3, 0xa002, 4))
            if (ids == null) wire.received.add(header(3, 0x2019, 5)) else wire.handles(5, *ids)
            wire.received.addAll(listOf(header(3, 0xa001, 6), ok(7), ok(8)))
            val pipe = PtpPipe(wire, Consent(monitor = true)) {}
            pipe.open()
            val source = pipe.xt5Viewfinder(XT5_TETHER_PID, stillDevice, stillCamera)!!
            source.read()
            source.stopForCapture(still)
            assertTrue(pipe.close())
            val stops = wire.sent.filter { little(it).getShort(6).toInt() == 0x1018 }
            assertEquals(listOf(FUJI_LIVE_HANDLE, 1, 0), stops.map { little(it).getInt(12) })
            assertTrue(wire.deletes().isEmpty())
        }
    }

    @Test fun repeatedBusyStopsRequireLiveAbsenceBeforeAnyStillReleaseAndDenialNeverFallsThrough() {
        for (case in 0..2) {
            val wire = Packets()
            wire.received.addAll(listOf(ok(0), ok(1)))
            wire.frame(2)
            if (case == 0) {
                wire.received.add(header(3, 0x200f, 4))
            } else {
                for (tx in 4..8) wire.received.add(header(3, 0xa001, tx))
                if (case == 1) for (tx in 9..11) wire.handles(tx, still.handle, FUJI_LIVE_HANDLE) else {
                    wire.handles(9, still.handle)
                    wire.preflight(tx = 10)
                    wire.received.add(ok(14))
                }
            }
            val pipe = PtpPipe(wire, Consent(monitor = true, releaseStills = true), pause = {}) {}
            pipe.open()
            val source = pipe.xt5Viewfinder(XT5_TETHER_PID, stillDevice, stillCamera)!!
            val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera)!!
            source.read()
            if (case == 0) assertThrows(PtpRefused::class.java) { source.stopForCapture(still) }
            else source.stopForCapture(still)
            if (case == 1) {
                val error = assertThrows(LinkError::class.java) { release.release(still) { true } }
                assertEquals(tr(R.string.live_stop_unconfirmed), error.detail)
            } else assertEquals(case == 2, release.release(still) { true })
            assertEquals(if (case == 2) 1 else 0, wire.deletes().size)
            assertTrue(wire.received.isEmpty())
            if (case == 0) assertEquals(5, wire.sent.size)
        }
    }

    @Test fun shutterDrainsOneListedLiveJpegOnlyUnderBothGrantsBeforeStopping() {
        for (case in listOf("jpeg", "protected", "wrong store", "invalid", "refused", "no still")) {
            val w = Packets()
            w.received.addAll(listOf(ok(0), ok(1)))
            w.frame(2)
            w.received.add(ok(4))
            var next = 5
            if (case != "no still") {
                w.handles(next++, FUJI_LIVE_HANDLE, still.handle)
                if (case == "wrong store") {
                    w.received.addAll(listOf(previewInfo(jpeg.size, storage = FUJI_STILLS, tx = next), ok(next)))
                    next++
                } else {
                    val info = previewInfo(jpeg.size, protection = if (case == "protected") 1 else 0, tx = next)
                    w.frame(next, info, if (case == "invalid") ByteArray(jpeg.size) else jpeg)
                    next += 2
                    if (case == "jpeg" || case == "refused") {
                        w.received.add(if (case == "jpeg") ok(next) else header(3, 0x200f, next))
                        next++
                    }
                }
            }
            w.received.addAll(listOf(ok(next), ok(next + 1)))
            val pipe = PtpPipe(w, Consent(monitor = true, previewCleanup = true, releaseStills = case != "no still")) {}
            pipe.open()
            val live = pipe.xt5Viewfinder(XT5_TETHER_PID, stillDevice, stillCamera)!!
            assertNotNull(live.read())
            live.stopForCapture(still)
            assertTrue(pipe.close())
            assertTrue(w.received.isEmpty())
            assertEquals(case, if (case in listOf("jpeg", "refused")) 2 else 1, w.deletes().size)
            assertTrue(w.deletes().all { little(it).getInt(12) == FUJI_LIVE_HANDLE })
            assertEquals(1, w.sent.count { little(it).getShort(6).toInt() == 0x101c })
        }
    }

    @Test fun fiveA002StopsWaitForAConfirmedAbsenceAndStillRequireExactHead() {
        for (case in listOf("gone", "wrong head", "missing", "invalid", "busy")) {
            val w = Packets()
            w.received.addAll(listOf(ok(0), ok(1)))
            w.frame(2)
            w.received.add(header(3, 0xa002, 4))
            w.handles(5, still.handle, FUJI_LIVE_HANDLE)
            for (tx in 6..9) w.received.add(header(3, 0xa002, tx))
            w.handles(10, still.handle, FUJI_LIVE_HANDLE)
            when (case) {
                "missing" -> w.handles(11, 8)
                "invalid" -> w.handles(11, still.handle, -1)
                "busy" -> for (tx in 11..12) w.received.add(header(3, 0x2019, tx))
                else -> {
                    w.handles(11, still.handle)
                    if (case == "gone") {
                        w.preflight(tx = 12)
                        w.received.add(ok(16))
                    } else {
                        w.prop(12, 5)
                        w.dataset(Op.STORE_INFO, 13, storeInfo())
                        w.handles(14, 6, still.handle)
                    }
                }
            }
            val pipe = PtpPipe(w, Consent(monitor = true, releaseStills = true), pause = {}) {}
            pipe.open()
            val live = pipe.xt5Viewfinder(XT5_TETHER_PID, stillDevice, stillCamera)!!
            val release = pipe.xt5StillRelease(XT5_TETHER_PID, stillDevice, stillCamera)!!
            live.read()
            live.stopForCapture(still)
            if (case == "wrong head" || case == "busy") {
                val error = assertThrows(LinkError::class.java) { release.release(still) { true } }
                assertEquals(tr(if (case == "busy") R.string.live_stop_unconfirmed else R.string.still_not_first), error.detail)
            }
            else assertEquals(case, case == "gone", release.release(still) { true })
            assertEquals(if (case == "gone") listOf(still.handle) else emptyList(), w.deletes().map { little(it).getInt(12) })
            assertTrue(w.received.isEmpty())
        }
    }

    @Test fun liveViewRequiresOptInExactIdentityModeStoreAndOperations() {
        val wire = Packets()
        for (choice in listOf(null, Consent(), Consent(RecordingTarget.PHONE_AND_CARD, true), Consent(previewCleanup = true))) {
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

    @Test fun readOnlyFrameSurvivingShutterAndManualRestartMustChangeBeforePublication() {
        val states = mutableListOf<LiveFeed>()
        val frame = ByteArray(154_390)
        val monitor = LiveMonitor(object : LiveSource {
            override fun read() = frame.copyOf()
            override fun stop() {}
        }, states::add) {}
        assertTrue(monitor.tick(0, true, 0))
        monitor.suspendPreview(still)
        monitor.afterCapture()
        assertTrue(monitor.tick(1000, true, 0))
        assertNull(states.last().jpeg)
        assertFalse(monitor.tick(7000, true, 0))
        assertEquals(tr(R.string.live_stale_readonly), states.last().issue)
        monitor.afterCapture()
        assertFalse(monitor.tick(7100, true, 0))
        assertTrue(monitor.tick(7200, true, 1))
        assertEquals(1, states.count { it.jpeg != null })
        frame[12] = 1
        assertTrue(monitor.tick(7300, true, 1))
        assertArrayEquals(frame, states.last().jpeg)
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
        monitor.afterCapture()
        assertFalse(monitor.tick(6100, true, 0))
        assertTrue(monitor.tick(6200, true, 1))
        assertNull(states.last().jpeg)
        frame++
        assertTrue(monitor.tick(6270, true, 1))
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

    @Test fun completedCaptureRecoversTemporaryFrameFailureWithBoundedWaitButNeverOverridesDenial() {
        for (op in listOf(0x101c, Op.OBJECT, Op.INFO)) {
            var failure: Int? = 0xa002
            val frames = mutableListOf<LiveFeed>()
            val monitor = LiveMonitor(object : LiveSource {
                override fun read(): ByteArray {
                    failure?.let { throw PtpRefused(op, it) }
                    return byteArrayOf(7)
                }
                override fun stop() {}
            }, frames::add) {}
            assertTrue(monitor.tick(0, true, 0))
            assertFalse(monitor.tick(2500, true, 0))
            monitor.afterCapture()
            assertTrue(monitor.tick(3000, true, 0))
            assertTrue(monitor.tick(6000, true, 0))
            failure = null
            assertTrue(monitor.tick(6500, true, 0))
            assertNotNull(frames.last().jpeg)
            monitor.suspendPreview()
            monitor.afterCapture()
            failure = 0x2019
            assertTrue(monitor.tick(7000, true, 0))
            assertFalse(monitor.tick(13000, true, 0))
            failure = 0x200f
            assertFalse(monitor.tick(14000, true, 1))
            failure = null
            monitor.afterCapture()
            assertFalse(monitor.tick(15000, true, 1))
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
        assertNull(states.last().jpeg)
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
