package studio.fujilink

import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import studio.fujilink.core.*
import studio.fujilink.preview.*
import studio.fujilink.transfer.*
import studio.fujilink.usb.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset

class TransferTest {
    companion object {
        @BeforeClass @JvmStatic fun localization() = TestText.install()
    }

    private val photo = RemotePhoto("body", 3, 42, 1, "DSCF0001.RAF", 46_000_000, 1254, 0, 0x3000, 7728, 5152, 256)

    @Test fun onlyAnUnambiguousPendingPhotoKeepsItsSettlingTimeAfterRenumbering() {
        val first = photo.copy(storage = FUJI_STILLS, handle = 1)
        val pending = first.copy(name = "DSCF0002.RAF", handle = 2)
        val times = mapOf(1 to 100L, 2 to 310L)
        fun snapshot(vararg photos: RemotePhoto) = pendingStillTimes(photos.toList(), setOf(2), times)
        val carried = snapshot(first, pending)
        assertEquals(mapOf(pending.copy(handle = 0) to 310L), carried)
        assertFalse(carried.containsKey(pending.copy(handle = 0, bytes = pending.bytes + 1)))
        assertFalse(carried.containsKey(pending.copy(handle = 0, thumbBytes = 17)))
        assertTrue(snapshot(pending, pending.copy(handle = 3)).isEmpty())
        assertTrue(snapshot(pending.copy(storage = 3)).isEmpty())
        assertTrue(snapshot(pending.copy(takenAt = 0, modifiedAt = 0)).isEmpty())
        assertTrue(snapshot(first).isEmpty())
    }

    @Test fun releasedImageHeaderComesFromTheHashedBytesEvenAcrossShortReads() {
        val jpeg = byteArrayOf(-1, -40, -1, -31) + ByteArray(28)
        val raf = "FUJIFILMCCD-RAW ".toByteArray() + ByteArray(48)
        val heif = byteArrayOf(0, 0, 0, 24) + "ftypheix".toByteArray() + ByteArray(12)
        for ((kind, bytes) in listOf(MediaKind.JPEG to jpeg, MediaKind.RAF to raf, MediaKind.HEIF to heif)) {
            val header = ByteArray(16)
            val disk = hashFile(ByteArrayInputStream(bytes), bytes.size.toLong(), ByteArray(3), header)
            assertEquals(hashFile(ByteArrayInputStream(bytes), bytes.size.toLong()), disk)
            assertArrayEquals(bytes.copyOf(16), header)
            for (type in MediaKind.entries) assertEquals(type == kind, matchesStillHeader(type, header))
            assertFalse(matchesStillHeader(kind, ByteArray(16)))
            assertFalse(matchesStillHeader(kind, bytes.copyOf(5)))
        }
        assertFalse(matchesStillHeader(MediaKind.HEIF, ByteArray(4) + "ftypmp42".toByteArray() + ByteArray(4)))
    }

    @Test fun photosOnlyOverridesOldRulesJustForThisSession() {
        val saved = Options(mode = Mode.READER, readerRule = Selection.MANUAL, tetherRule = Selection.MANUAL,
            auto = false, autoPreview = false, filter = Filter.RAF, readBackSource = false)
        val q = SessionQueue("usb", Mode.TETHER)
        val instant = saved.forSession(q.photosOnly)
        assertNotNull(q.monitorSession)
        assertFalse(q.monitorRequested)
        assertTrue(instant.autoPreview)
        assertFalse(instant.useViewfinder)
        assertFalse(instant.readBackSource)
        for (suffix in listOf("JPG", "RAF", "HIF", "HEIC", "HEIF")) {
            val original = photo.copy(name = "TEST.$suffix")
            assertTrue(instant.accepts(original, true))
            assertFalse(instant.accepts(original, false))
        }
        assertSame(saved, saved.forSession(SessionQueue("usb", Mode.READER).photosOnly))
        assertSame(saved, saved.forSession(SessionQueue("usb", Mode.TETHER, true).photosOnly))
        assertFalse(saved.auto)
        assertEquals(Selection.MANUAL, saved.readerRule)
    }

    @Test fun releaseOverridesManualFiltersAndSourceOptOutOnlyForThisConnection() {
        val saved = Options(tetherRule = Selection.MANUAL, filter = Filter.JPEG, auto = false,
            readBackSource = false, autoPreview = false)
        for (photosOnly in listOf(true, false)) {
            val options = saved.forSession(photosOnly, true)
            assertTrue(options.readBackSource)
            assertEquals(!photosOnly, options.useViewfinder)
            assertEquals(photosOnly, options.autoPreview)
            assertTrue(options.accepts(photo, true))
            assertFalse(options.accepts(photo, false))
        }
        assertFalse(saved.readBackSource)
        assertFalse(saved.auto)
    }

    @Test fun photoPairsAndNonPhotos() {
        assertEquals(MediaKind.RAF, photo.kind())
        for (ext in listOf("JPG", "jpg", "JPEG", "Jpe")) assertEquals(MediaKind.JPEG, mediaKind("a.$ext"))
        for (ext in listOf("HIF", "HEIF", "heic")) assertEquals(MediaKind.HEIF, mediaKind("a.$ext"))
        assertEquals(MediaKind.OTHER, mediaKind("a.dng"))
        assertNull(mediaKind("a.MOV"))
        assertNull(mediaKind("a.jpg", 0x3001))
        assertFalse(photo.copy(bytes = 0xffff_ffffL).isReady())
        assertTrue(Filter.PAIR.accepts(MediaKind.RAF))
        assertTrue(Filter.PAIR.accepts(MediaKind.JPEG))
        assertFalse(Filter.PAIR.accepts(MediaKind.HEIF))
    }

    @Test fun sourceIdentityIsNotAFileName() {
        listOf(photo.copy(camera = "other"), photo.copy(storage = 5), photo.copy(name = "DSCF0001.JPG"),
            photo.copy(bytes = photo.bytes+1), photo.copy(takenAt = 9999), photo.copy(handle = 23)).forEach {
            assertNotEquals(photo.key(), it.key())
            assertFalse(photo.sameObject(it))
        }
    }

    @Test fun importRulesAreIndependent() {
        val reader = Options()
        assertTrue(reader.accepts(photo, false))
        val tether = reader.copy(mode = Mode.TETHER)
        assertFalse(tether.accepts(photo, false))
        assertTrue(tether.accepts(photo, true))
        assertFalse(tether.copy(filter = Filter.JPEG).accepts(photo, true))
        assertFalse(tether.copy(auto = false).accepts(photo, true))
        assertFalse(tether.withRule(Selection.MANUAL).accepts(photo, true))
        assertEquals(Selection.UNSEEN, tether.withRule(Selection.MANUAL).copy(mode = Mode.READER).rule)
    }

    @Test fun folderAndNameSafety() {
        assertTrue(validFolder("Fujilink/棚拍 2"))
        listOf("", "/photos", "..", "../foo", "A//B", ".hidden", "x?", "x:", "x\u0000", "foo/", "a\\b",
            "a.\u0020", "a/..", "a/b/c/d/e/f").forEach { assertFalse(it, validFolder(it)) }
        assertNull(mediaKind("../original.RAF"))
        assertNull(mediaKind("folder\\a.jpg"))
        val timestamp = Instant.parse("2024-08-21T23:17:05Z").toEpochMilli()
        assertEquals("Pictures/Fujilink/2024-08-22/", dateFolder("Fujilink", timestamp, ZoneOffset.ofHours(8)))
    }

    @Test fun digestUsesStreamAndFreshDiskRead() {
        val output = ByteArrayOutputStream()
        val sink = VerifiedStream(3, output)
        val input = "zabcde".toByteArray()
        sink.accept(input, 1, 1)
        sink.accept(input, 2, 2)
        val stream = sink.complete()
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", stream.sha256)
        val disk = hashFile(ByteArrayInputStream(output.toByteArray()), 3)
        verify(stream, disk, stream)
        assertThrows(IntegrityError::class.java) { verify(stream, disk.copy(sha256 = "wrong")) }
        assertThrows(IntegrityError::class.java) { verify(stream, disk, stream.copy(size = 4)) }
        assertThrows(IntegrityError::class.java) { hashFile(ByteArrayInputStream(input), 7) }
        assertThrows(IntegrityError::class.java) { hashFile(ByteArrayInputStream(input), 4) }
        assertThrows(IntegrityError::class.java) { VerifiedStream(0).complete() }
    }

    @Test fun streamLargeRafInConstantSpace() {
        val block = ByteArray(128 * 1024) { (it * 31).toByte() }
        val expected = 1024L * block.size
        val stream = VerifiedStream(expected)
        val reference = MessageDigest.getInstance("SHA-256")
        repeat(1024) {
            block[0] = it.toByte()
            reference.update(block)
            stream.accept(block, 0, block.size)
        }
        assertEquals(Digest(expected, reference.digest().asHex()), stream.complete())
    }

    @Test fun timingRequiresActualInput() {
        val meter = Meter(100)
        assertNull(meter.sample(100, 0, 2000))
        assertNull(meter.sample(200, 1000, 2000))
        assertEquals(4000L, meter.sample(350, 1000, 2000))
        val p = Progress("id","a",TransferStage.COPYING)
        assertNull(p.ratio)
        assertNull(p.secondsLeft)
        assertEquals(2L, p.copy(bytes = 999, total = 2000, bytesPerSecond = 1000).secondsLeft)
        val checking = p.copy(stage = TransferStage.SOURCE, bytes = 1500, total = 2000, bytesPerSecond = 1000)
        assertEquals(.75f, checking.ratio)
        assertEquals(1L, checking.secondsLeft)
        assertNull(checking.copy(stage = TransferStage.DISK).ratio)
        assertNull(checking.copy(stage = TransferStage.PUBLISHING).ratio)
    }

    @Test fun burstAndReusedHandles() {
        val index = ObjectIndex()
        index.diff(intArrayOf(8, 21, 90))
        assertFalse(index.isNew(8))
        val burst = (100..2099).toList()
        val added = index.diff((listOf(8, 21) + burst).toIntArray())
        assertEquals(2000, added.first.size)
        assertEquals(setOf(90), added.second)
        assertTrue(index.isNew(175))
        assertFalse(index.isNew(21))
        index.diff(intArrayOf(8, 21, 90))
        assertTrue(index.isNew(90))
        assertTrue(index.diff(intArrayOf(90, 21, 8)).first.isEmpty())
    }

    @Test fun rafEmbeddedOffsetsAreBounded() {
        val b = ByteBuffer.allocate(96)
        b.put("FUJIFILMCCD-RAW ".toByteArray())
        b.position(84)
        b.putInt(142).putInt(200).putInt(342)
        assertEquals(RafPreview(142,200,342), rafPreview(b.array(), 1_000))
        assertNull(rafPreview(b.array(), 300))
        b.putInt(88, -1)
        assertNull(rafPreview(b.array(), 300))
        assertNull(rafPreview(ByteArray(10), 2000))
        val segment = Segment(ByteArrayInputStream("abcXYZ".toByteArray()), 3)
        assertEquals("abc", segment.readBytes().decodeToString())
    }

    @Test fun makerNotesHandleFujiColorAndMonochrome() {
        val arr = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)
        arr.put("FUJIFILM".toByteArray()).putInt(12).putShort(3)
        fun tag(t: Int, value: Int) { arr.putShort(t.toShort()).putShort(3).putInt(1).putShort(value.toShort()).putShort(0) }
        tag(0x1401, 0x600); tag(0x1002, 0x100); tag(0x1003, 0)
        assertEquals(FujiNotes("CLASSIC CHROME","晴天"), readFujiNotes(arr.array()))
        arr.putShort(46, 0x502)
        assertEquals("ACROS + Ye", readFujiNotes(arr.array()).film)
        arr.putInt(8, Int.MAX_VALUE)
        assertEquals(FujiNotes(), readFujiNotes(arr.array()))
    }
}
