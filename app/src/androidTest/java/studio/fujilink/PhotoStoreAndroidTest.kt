package studio.fujilink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.Channel
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import studio.fujilink.core.*
import studio.fujilink.data.*
import studio.fujilink.preview.PhotoDecoder
import studio.fujilink.transfer.*
import studio.fujilink.usb.*
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/** Test-only, deterministic byte source. All MediaStore and Room operations run on Android. */
@RunWith(AndroidJUnit4::class)
class PhotoStoreAndroidTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val resolver = context.contentResolver
    private lateinit var db: Library
    private lateinit var dao: LibraryDao
    private lateinit var store: PhotoStore
    private val folder = "FujilinkTest-${UUID.randomUUID()}"
    private val opts = Options(folder = folder)
    private val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, Library::class.java).build()
        dao = db.dao()
        store = PhotoStore(resolver, dao) {}
    }

    private fun testRows(): List<Uri> {
        val result = mutableListOf<Uri>()
        val query = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        @Suppress("DEPRECATION")
        val all = MediaStore.setIncludePending(collection)
        resolver.query(all, arrayOf("_id"), query, arrayOf("Pictures/$folder/%"), null)?.use { c ->
            while (c.moveToNext()) result.add(Uri.withAppendedPath(collection, c.getLong(0).toString()))
        }
        return result
    }
    @After fun cleanup() {
        testRows().forEach { resolver.delete(it, null, null) }
        db.close()
    }

    private open class Fixture(val photo: RemotePhoto, val content: (Sink, Int) -> Unit) : CameraPort {
        var reads = 0
        override val info = CameraInfo("test", "test", "", "test", emptySet(), emptySet(),
            listOf(Store(3, "", null, null)))
        override fun refresh() = info
        override fun handles() = intArrayOf(photo.handle)
        override fun inspect(handle: Int) = photo
        override fun thumb(photo: RemotePhoto) = null
        override suspend fun stream(photo: RemotePhoto, sink: Sink) = content(sink, ++reads)
        override suspend fun event(waitMs: Long): CameraEvent? = null
        override fun close() {}
    }

    private fun remote(name: String, size: Long, handle: Int = 1) =
        RemotePhoto("test", 3, handle, 0, name, size, 1_740_000_000_000, 0, 0x3000, 300, 200, 0)

    private suspend fun copy(fixture: Fixture, options: Options = opts): Saved {
        val p = fixture.photo
        val task = TransferTask(p.key(), p, System.currentTimeMillis(), true)
        dao.enqueue(listOf(task))
        return store.save(fixture, task, options, 1) {}
    }

    private fun material(name: String, content: ByteArray, handle: Int = 1) =
        Fixture(remote(name, content.size.toLong(), handle)) { sink, _ -> sink(content, 0, content.size) }

    private fun jpeg(color: Int): ByteArray {
        val tmp = File.createTempFile("exif", ".jpg", context.cacheDir)
        return try {
            val image = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
            image.eraseColor(color)
            tmp.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            image.recycle()
            val e = ExifInterface(tmp)
            e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2024:09:17 09:11:22")
            e.setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            e.setAttribute(ExifInterface.TAG_MODEL, "EXIF fixture")
            e.saveAttributes()
            tmp.readBytes()
        } finally { tmp.delete() }
    }

    @Test fun originalBytesExifGalleryAndPersistentRating() = runBlocking {
        val original = jpeg(0xffbb3355.toInt())
        assertTrue(validPreview(original))
        val source = material("DSCF0100.JPG", original)
        val result = copy(source)
        assertTrue(result.fresh)
        assertEquals(2, source.reads)
        val photo = result.photo
        assertEquals("DSCF0100.JPG", photo.displayName)
        assertEquals("Pictures/$folder/2024-09-17/", photo.directory)
        assertEquals("源文件复读一致", photo.sourceCheck)
        val uri = Uri.parse(photo.uri)
        assertArrayEquals(original, resolver.openInputStream(uri)!!.use { it.readBytes() })
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null,null,null)!!.use {
            assertTrue(it.moveToNext())
            assertEquals(0,it.getInt(0))
        }
        val frame = PhotoDecoder.frame(resolver, photo)!!
        assertEquals(90, frame.rotation)
        assertEquals("EXIF fixture", frame.exif?.getAttribute(ExifInterface.TAG_MODEL))
        assertEquals(200, frame.displayWidth)
        assertNotNull(PhotoDecoder.tile(resolver, photo, Rect(0,0,100,90)))
        assertEquals(0, dao.pending().size)
        assertTrue(dao.tasks().first().isEmpty())
        dao.favorite(photo.sha256)
        dao.rate(photo.sha256, 5)
        assertEquals(5, dao.bySource(source.photo.key())!!.stars)
        assertTrue(dao.photos().first().single().favorite)
    }

    @Test fun identicalContentIsDeduplicatedDifferentBytesSurviveNameCollision() = runBlocking {
        val a = jpeg(0xffff0000.toInt())
        val b = jpeg(0xff00ff00.toInt())
        val first = copy(material("DSCF0001.JPG", a))
        val duplicate = copy(material("DSCF0001.JPG", a,2))
        val second = copy(material("DSCF0001.JPG", b,3))
        assertFalse(duplicate.fresh)
        assertEquals(first.photo.uri, duplicate.photo.uri)
        assertNotEquals(first.photo.uri, second.photo.uri)
        assertEquals(first.photo.displayName, second.photo.displayName)
        assertArrayEquals(a, resolver.openInputStream(Uri.parse(first.photo.uri))!!.use { it.readBytes() })
        assertArrayEquals(b, resolver.openInputStream(Uri.parse(second.photo.uri))!!.use { it.readBytes() })
        assertEquals(2, dao.photos().first().size)
        assertEquals(2, testRows().size)
    }

    @Test fun rafEmbeddedPreviewIsReadWithoutChangingRawBytes() = runBlocking {
        val embedded = jpeg(0xff44aa22.toInt())
        val payload = ByteBuffer.allocate(300 + embedded.size)
        payload.put("FUJIFILMCCD-RAW ".toByteArray())
        payload.position(84)
        payload.putInt(200).putInt(embedded.size).putInt(200 + embedded.size)
        payload.position(200)
        payload.put(embedded)
        payload.putInt(2).putShort(0x100).putShort(4).putShort(5200).putShort(7800)
            .putShort(0x111).putShort(4).putShort(5152).putShort(7728)
        val result = copy(material("DSCF7770.RAF", payload.array()))
        assertEquals("DSCF7770.RAF", result.photo.displayName)
        val preview = PhotoDecoder.frame(resolver, result.photo)
        assertNotNull(preview)
        assertEquals(300, preview!!.width)
        assertEquals(7728 to 5152, preview.rawSize)
        assertArrayEquals(payload.array(), resolver.openInputStream(Uri.parse(result.photo.uri))!!.use { it.readBytes() })
    }

    @Test fun extensionAndUnknownPreviewNeverBlockImport() = runBlocking {
        for (ext in listOf("HIF", "HEIF", "HEIC", "RAF", "DNG")) {
            val content = ByteArray(2048) { (it + ext.hashCode()).toByte() }
            val file = "DSCF1234.$ext"
            val result = copy(material(file, content), opts.copy(readBackSource = false))
            assertEquals(file, result.photo.displayName)
            assertArrayEquals(content, resolver.openInputStream(Uri.parse(result.photo.uri))!!.use { it.readBytes() })
            if (ext == "RAF") assertNull(PhotoDecoder.frame(resolver, result.photo))
        }
    }

    @Test fun shortStreamDisconnectAndCorruptRereadNeverPublish() = runBlocking {
        for (failure in 0..2) {
            val src = Fixture(remote("DSCF000$failure.RAF", 8192, failure+1)) { sink, n ->
                val part = ByteArray(4096) { if (n == 1) 3 else 4 }
                sink(part,0,part.size)
                if (failure == 1) throw IOException("interrupt")
                if (failure == 2) sink(part,0,part.size)
            }
            assertTrue(runCatching { copy(src) }.exceptionOrNull() is IOException)
        }
        assertTrue(dao.photos().first().isEmpty())
        assertTrue(dao.pending().isEmpty())
        assertEquals(3, dao.tasks().first().size)
        assertTrue(testRows().isEmpty())
    }

    @Test fun largeFileStreamingWithIndependentRead() = runBlocking {
        val block = ByteArray(128*1024) { it.toByte() }
        val repeats = 640
        val reference = MessageDigest.getInstance("SHA-256")
        val source = Fixture(remote("DSCF4000.RAF", repeats * block.size.toLong())) { sink, pass ->
            repeat(repeats) {
                block[0] = it.toByte()
                if (pass == 1) reference.update(block)
                sink(block, 0, block.size)
            }
        }
        val p = source.photo
        val task = TransferTask(p.key(), p, System.currentTimeMillis(), true)
        dao.enqueue(listOf(task))
        val progress = mutableListOf<Progress>()
        val start = SystemClock.elapsedRealtime()
        val result = store.save(source, task, opts, 1, progress::add)
        val elapsed = SystemClock.elapsedRealtime() - start
        for (stage in listOf(TransferStage.COPYING, TransferStage.SOURCE)) {
            val samples = progress.filter { it.stage == stage }
            assertEquals(0L, samples.first().bytes)
            assertEquals(p.bytes, samples.last().bytes)
            assertTrue(samples.zipWithNext().all { (a, b) -> b.bytes >= a.bytes })
            assertTrue(samples.last().bytesPerSecond!! > 0L)
        }
        Log.i("FujilinkTest", "80 MiB test source, no USB: first pass ${result.photo.elapsedMs} ms, verified $elapsed ms")
        assertEquals(2, source.reads)
        assertEquals(reference.digest().asHex(), result.photo.sha256)
        assertTrue(store.exists(result.photo))
        assertEquals(80L * 1024 * 1024, result.photo.bytes)
    }

    @Test fun journalRecoversOnlyVerifiedWritesAndCleansInterruptedWrites() = runBlocking {
        val raw = jpeg(0xff198a6e.toInt())
        fun allocate(name: String): Uri {
            val values = android.content.ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$folder/")
                put(MediaStore.MediaColumns.MIME_TYPE,"image/jpeg")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            return resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
        }
        val unverified = allocate("discard.jpg")
        val safe = allocate("test.jpg")
        resolver.openOutputStream(safe)!!.use { it.write(raw) }
        val sha = MessageDigest.getInstance("SHA-256").digest(raw).asHex()
        val photo = Photo(sha, safe.toString(), "test.jpg", "test.jpg", "Pictures/$folder/",
            raw.size.toLong(), 1,2,3,"测试")
        dao.journal(PendingWrite(unverified.toString(), "old", "test"))
        dao.journal(PendingWrite(safe.toString(), "new", "test", photo))
        store.recover()
        assertTrue(dao.pending().isEmpty())
        assertNull(dao.bySource("old"))
        assertEquals(photo, dao.bySource("new"))
        assertEquals(safe.lastPathSegment, testRows().single().lastPathSegment)
        store.recover()
        assertEquals(1, dao.photos().first().size)
    }

    @Test fun publicationRetryChecksExistingBytesAndNeverDownloadsTwice() = runBlocking {
        val data = jpeg(0xff345678.toInt())
        val port = material("RECOVERY.JPG", data)
        val saved = copy(port).photo
        val entry = PendingWrite(saved.uri, port.photo.key(), port.photo.camera, saved)
        val uri = Uri.parse(saved.uri)
        dao.journal(entry)
        // Simulate a stopped process between MediaStore publish and the Room transaction.
        val recovered = copy(port)
        assertEquals(saved, recovered.photo)
        assertTrue(dao.pending().isEmpty())
        assertEquals(1, testRows().size)
        assertEquals(2, port.reads)
        dao.journal(entry)
        val changed = data.copyOf().also { it[it.lastIndex - 10]++ }
        resolver.openOutputStream(uri, "wt")!!.use { it.write(changed) }
        assertTrue(runCatching { copy(port) }.exceptionOrNull() is IntegrityError)
        assertEquals(1, dao.pending().size)
        assertEquals(1, dao.queuedCount().first())
        assertEquals(2, port.reads)
        assertEquals(1, testRows().size)
        assertArrayEquals(changed, resolver.openInputStream(uri)!!.use { it.readBytes() })
    }

    @Test fun queueRunsSeriallyResumesAndRetriesAfterBadDigest() = runBlocking {
        val runtime = TransferRuntime(LinkHub(context as Fujilink), dao, store,
            MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val queue = SessionQueue("test", Mode.TETHER)
        val objects = MutableStateFlow((1..2).toList())
        val events = Channel<CameraEvent>(Channel.UNLIMITED)
        val calls = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        val busy = java.util.concurrent.atomic.AtomicInteger()
        val port = object : CameraPort {
            override val info = CameraInfo("test","test","","test", emptySet(), emptySet(),
                listOf(Store(3,"",null,null,true)))
            override fun refresh() = info
            override fun handles() = objects.value.toIntArray()
            override fun inspect(handle: Int) = remote("FRAME$handle.RAF", 32768, handle)
            override fun thumb(photo: RemotePhoto) = null
            override suspend fun event(waitMs: Long) = events.tryReceive().getOrNull()
            override suspend fun stream(photo: RemotePhoto, sink: Sink) {
                check(busy.incrementAndGet() == 1)
                try {
                    val n = calls.merge(photo.handle, 1, Int::plus)!!
                    val change = if (photo.handle == 3 && n == 2) 100 else 0
                    val block = ByteArray(4096) { (photo.handle + change).toByte() }
                    repeat(8) { sink(block,0,block.size) }
                } finally { busy.decrementAndGet() }
            }
            override fun close() {}
        }
        runtime.hub.paused.value = true
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(10_000) { runtime.hub.state.first { it.phase == Phase.READY } }
            assertTrue(dao.tasks().first().isEmpty())
            // One real engine handles an event and an entire batch observable only via list diff.
            objects.value = (1..14).toList()
            events.send(CameraEvent(0x4002, 3))
            withTimeout(10_000) { dao.tasks().first { it.size == 12 } }
            assertTrue(calls.isEmpty())
            runtime.hub.paused.value = false
            withTimeout(30_000) { dao.photos().first { it.size == 12 } }
            assertTrue(dao.tasks().first().isEmpty())
            assertEquals(4, calls[3])
            assertNull(calls[1])
            assertNull(calls[2])
            assertEquals(12, testRows().size)
            assertTrue(dao.pending().isEmpty())
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun monitoringYieldsToOriginalAndResumesAfterVerifiedSave() = runBlocking {
        val bytes = jpeg(0xff746729.toInt())
        val shot = remote("ORIGINAL.JPG", bytes.size.toLong())
        val watching = MutableStateFlow(false)
        val captured = MutableStateFlow(false)
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val queue = SessionQueue("test", Mode.TETHER, true)
        val port = object : Fixture(shot, { sink, _ ->
            check(!watching.value && hub.live.value.jpeg == null)
            sink(bytes, 0, bytes.size)
        }) {
            override fun handles() = if (captured.value) intArrayOf(shot.handle) else intArrayOf()
            override val viewfinder = object : LiveSource {
                private var index = 0
                override fun read(): ByteArray {
                    check(hub.progress.value == null)
                    watching.value = true
                    return byteArrayOf((++index).toByte())
                }
                override fun stop() { watching.value = false }
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(10_000) { hub.state.first { it.phase == Phase.READY } }
            assertFalse(watching.value)
            hub.monitoring.value = true
            withTimeout(5000) { hub.live.first { it.jpeg != null } }
            assertTrue(testRows().isEmpty())
            captured.value = true
            val verified = withTimeout(10_000) { hub.received.first { it != null } }!!
            assertEquals(queue.monitorSession, hub.state.value.monitorSession)
            assertNull(hub.showLatest.value)
            assertEquals(2, port.reads)
            assertEquals(shot.name, verified.photo.original)
            assertEquals(verified.photo, dao.newest().first())
            assertEquals(1, testRows().size)
            withTimeout(5000) { hub.live.first { it.jpeg != null } }
            hub.monitoring.value = false
            withTimeout(5000) { watching.first { !it } }
            assertNull(hub.live.value.jpeg)
            assertTrue(dao.tasks().first().isEmpty())
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun burstChecksForSilentSecondFileBeforeResumingAndNeverImportsLiveObjects() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val queue = SessionQueue("burst", Mode.TETHER, true)
        val jpg = jpeg(0xff112233.toInt())
        val raf = ByteArray(32768) { it.toByte() }
        val first = remote("BURST.JPG", jpg.size.toLong())
        val second = remote("BURST.RAF", raf.size.toLong(), 2)
        val events = Channel<CameraEvent>(Channel.UNLIMITED)
        val captured = MutableStateFlow(false)
        val resumed = CompletableDeferred<Unit>()
        val files = mutableListOf<String>()
        val port = object : Fixture(first, { _, _ -> error("unexpected stream") }) {
            override val info = super.info.copy(isFuji = true, usbMode = 5)
            override fun handles() = when {
                !captured.value -> intArrayOf()
                files.size < 2 -> intArrayOf(FUJI_LIVE_HANDLE, 3, 1)
                else -> intArrayOf(FUJI_LIVE_HANDLE, 3, 1, 2)
            }
            override fun inspect(handle: Int) = when (handle) {
                1 -> first
                2 -> second
                3 -> first.copy(handle = 3, storage = FUJI_LIVE, name = "LIVE.JPG")
                else -> error("live handle entered the photo pipeline")
            }
            override suspend fun event(waitMs: Long) = events.tryReceive().getOrNull()
            override suspend fun stream(photo: RemotePhoto, sink: Sink) {
                check(hub.live.value.jpeg == null)
                files.add(photo.name)
                val bytes = if (photo == first) jpg else raf
                sink(bytes, 0, bytes.size)
            }
            override val viewfinder = object : LiveSource {
                override fun read(): ByteArray {
                    check(hub.progress.value == null)
                    if (files.isNotEmpty()) {
                        check(files.size == 4)
                        resumed.complete(Unit)
                    }
                    return jpg
                }
                override fun stop() {}
            }
        }
        hub.monitoring.value = true
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(5000) { hub.live.first { it.jpeg != null } }
            events.send(CameraEvent(0x4002, FUJI_LIVE_HANDLE))
            captured.value = true
            events.send(CameraEvent(0x4009, first.handle))
            withTimeout(10_000) { resumed.await() }
            assertEquals(listOf(first.name, first.name, second.name, second.name), files)
            assertEquals(setOf(first.name, second.name), dao.photos().first().map { it.original }.toSet())
            assertTrue(dao.tasks().first().isEmpty())
            assertEquals(2, testRows().size)
            assertNull(hub.showLatest.value)
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun pendingTasksRebindOnlyWhenMetadataMatchesAfterReconnect() = runBlocking {
        val source = material("RECONNECT.RAF", ByteArray(32768) { it.toByte() }, 99)
        val old = source.photo.copy(handle = 10, parent = 2)
        val wrong = source.photo.copy(handle = 11, takenAt = source.photo.takenAt + 1_000)
        dao.enqueue(listOf(old, wrong).map { TransferTask(it.key(), it, 1, true) })
        val queue = SessionQueue("test", Mode.READER)
        val runtime = TransferRuntime(LinkHub(context as Fujilink),dao,store,
            MutableStateFlow(opts.copy(readerRule = Selection.MANUAL)), {})
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, source, {}, {}).run() }
        try {
            withTimeout(12_000) { dao.photos().first { it.size == 1 } }
            val failed = dao.tasks().first().single()
            assertEquals(wrong.key(), failed.key)
            assertNotNull(failed.error)
            assertEquals(2,source.reads)
            assertNotNull(dao.bySource(source.photo.key()))
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun photosOnlyVerifiesEachNewShotWithoutTouchingLiveSource() = runBlocking {
        val shots = listOf(jpeg(0xff008811.toInt()), jpeg(0xff229933.toInt()))
        val files = shots.mapIndexed { i, bytes -> remote("IMAGE$i.JPG", bytes.size.toLong(), i + 1) }
        val captured = MutableStateFlow(0)
        val hub = LinkHub(context as Fujilink)
        val saved = opts.copy(mode = Mode.TETHER, tetherRule = Selection.MANUAL, auto = false, autoPreview = false,
            filter = Filter.RAF, useViewfinder = false)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(saved), {})
        val session = SessionQueue("test", Mode.TETHER, false)
        val port = object : Fixture(files[0], { _, _ -> error("unexpected stream") }) {
            override val info = super.info.copy(isFuji = true, usbMode = 5,
                stores = listOf(Store(3, "Still", null, null, volatile = true)))
            override fun handles() = IntArray(captured.value) { it + 1 }
            override fun inspect(handle: Int) = files[handle - 1]
            override suspend fun stream(photo: RemotePhoto, sink: Sink) {
                reads++
                val source = shots[photo.handle - 1]
                sink(source, 0, source.size)
            }
            override val viewfinder: LiveSource get() = error("unexpected live source")
        }
        hub.monitoring.value = true
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(5000) { hub.state.first { it.phase == Phase.READY } }
            assertTrue(hub.state.value.photosOnly)
            assertFalse(hub.state.value.liveSupported)
            assertNotNull(hub.state.value.monitorSession)
            for (i in files.indices) {
                captured.value = i + 1
                val received = withTimeout(8000) { hub.received.first { it?.photo?.original == files[i].name } }!!.photo
                assertEquals(SOURCE_VERIFIED, received.sourceCheck)
                assertArrayEquals(shots[i], resolver.openInputStream(Uri.parse(received.uri))!!.use { it.readBytes() })
                assertEquals((i + 1) * 2, port.reads)
            }
            assertEquals(2, dao.photos().first().size)
            assertEquals(0, dao.queuedCount().first())
            assertNull(hub.showLatest.value)
            assertEquals(saved, runtime.settings.value)
        } finally {
            worker.cancelAndJoin()
            session.close()
        }
    }

    private fun ramCamera(free: Int = 12) = CameraInfo("test", "X-T5", "", "test", emptySet(), emptySet(),
        listOf(Store(FUJI_STILLS, "Still", null, null, volatile = true, confirmedStillRam = true)),
        usbMode = 5, isFuji = true, mediaRecord = null, bufferFree = free)

    @Test fun thirtySixJpegsThroughPtpWithNonzeroAssociationAndImmediateSlotReuse() =
        transferBurst(RecordingTarget.UNCHANGED)

    @Test fun phoneOnlyCanDrainThirtySixVerifiedImagesWithSeparateReleasePermission() =
        transferBurst(RecordingTarget.PHONE_ONLY)

    @Test fun phoneAndCardCanDrainThirtySixVerifiedImagesWithSeparateReleasePermission() =
        transferBurst(RecordingTarget.PHONE_AND_CARD)

    @Test fun liveBurstsWithFiveA002StopsDrainThreeFullBuffersAndReturnToNewFrames() =
        transferBurst(RecordingTarget.PHONE_AND_CARD, monitor = true)

    private fun transferBurst(target: RecordingTarget, monitor: Boolean = false) = runBlocking {
        val hub = LinkHub(context as Fujilink)
        hub.monitoring.value = monitor
        val messages = mutableListOf<String>()
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts), messages::add)
        val session = SessionQueue("continuous", Mode.TETHER, monitor, releaseRequested = true, recording = target)
        val images = List(36) { jpeg(0xff124412.toInt() + it * 0x060302) }
        fun name(i: Int) = "BURST$i.JPG"
        fun text(s: String) = byteArrayOf((s.length + 1).toByte()) + (s + "\u0000").toByteArray(Charsets.UTF_16LE)
        val ram = little(ByteArray(26)).putShort(3).putShort(2).putShort(2).array() + text("Still")
        val ops = setOf(Op.PROP, Op.PROP_DESC, Op.SET_PROP, Op.STORE_INFO, Op.HANDLES, Op.INFO, Op.OBJECT, Op.DELETE) +
            if (monitor) setOf(0x101c, 0x1018) else emptySet()
        val device = DeviceDataset(0, ops, emptySet(), setOf(Fuji.MODE, Fuji.MEDIA, Fuji.FREE), "FUJIFILM", "X-T5", "", "")
        val desired = when (target) {
            RecordingTarget.UNCHANGED -> 3
            RecordingTarget.PHONE_AND_CARD -> 1
            RecordingTarget.PHONE_ONLY -> 4
        }
        var media = if (desired == 1) 4 else if (desired == 4) 1 else 3
        var settingTx: Int? = null
        var settingWrites = 0
        var mediaReads = 0
        val replies = ArrayDeque<ByteArray>()
        val events = ArrayDeque<CameraEvent>()
        var started = false
        var removed = 0
        var reads = 0
        var exposed = 0
        var preview = false
        var starts = 0
        var frames = 0
        var stopRefusals = 0
        var retiring = 0
        var liveReads = 0
        var liveClears = 0
        fun occupied() = minOf(12, exposed - removed)
        fun liveImage() = images[(starts + frames) % images.size]
        // Only the USB transport is substituted. Run the real PTP parser, single-object
        // release, both reads, MediaStore publication, Room queue and catalog reconciliation.
        val wire = object : Wire {
            override val packet = 512
            override fun send(data: ByteArray) {
                check(replies.isEmpty())
                val request = little(data)
                val op = request.getShort(6).toInt()
                val tx = request.getInt(8)
                fun container(type: Int, code: Int, n: Int = 0) = little(ByteArray(12)).putInt(n + 12)
                    .putShort(type.toShort()).putShort(code.toShort()).putInt(tx).array()
                fun answer(bytes: ByteArray) {
                    replies.add(container(2, op, bytes.size))
                    replies.add(bytes)
                }
                when (op) {
                    Op.OPEN, Op.CLOSE -> Unit
                    0x101c -> {
                        check(monitor && !preview && occupied() == 0 && retiring == 0)
                        preview = true
                        starts++
                        frames = 0
                    }
                    0x1018 -> {
                        check(monitor)
                        preview = false
                        if (occupied() > 0) {
                            if (request.getInt(12) == FUJI_LIVE_HANDLE) retiring = 2
                            stopRefusals++
                            replies.add(container(3, 0xa002))
                            return
                        }
                    }
                    Op.PROP_DESC -> {
                        check(!started && request.getInt(12) == Fuji.MEDIA)
                        answer(little(ByteArray(20)).putShort(Fuji.MEDIA.toShort()).putShort(4).put(1)
                            .putShort(4).putShort(media.toShort()).put(2).putShort(4)
                            .putShort(1).putShort(2).putShort(3).putShort(4).array())
                    }
                    Op.SET_PROP -> {
                        check(!started && target != RecordingTarget.UNCHANGED && settingWrites == 0)
                        if (request.getShort(4).toInt() == 1) {
                            check(settingTx == null && request.getInt(12) == Fuji.MEDIA)
                            settingTx = tx
                            return
                        }
                        check(settingTx == tx && data.size == 14 && request.getShort(4).toInt() == 2)
                        media = request.getShort(12).toInt()
                        check(media == desired)
                        settingWrites++
                    }
                    Op.PROP -> answer(when (request.getInt(12)) {
                        Fuji.MODE -> byteArrayOf(5, 0)
                        Fuji.MEDIA -> {
                            mediaReads++
                            byteArrayOf(media.toByte(), 0)
                        }
                        Fuji.FREE -> byteArrayOf((12 - occupied()).toByte(), 0)
                        else -> error("unexpected property")
                    })
                    Op.STORE_INFO -> {
                        check(request.getInt(12) == FUJI_STILLS)
                        answer(ram)
                    }
                    Op.HANDLES -> {
                        val global = request.getInt(12) == -1 && monitor
                        check((global || request.getInt(12) == FUJI_STILLS) && request.getLong(16) == 0L)
                        val liveListed = global && (preview || retiring > 0)
                        if (global && retiring > 0) retiring--
                        val count = occupied()
                        val size = if (liveListed) count + 1 else count
                        answer(little(ByteArray(4 + 4 * size)).apply {
                            putInt(size)
                            repeat(count) { putInt(it + 1) }
                            if (liveListed) putInt(FUJI_LIVE_HANDLE)
                        }.array())
                    }
                    Op.INFO -> {
                        val handle = request.getInt(12)
                        if (handle == FUJI_LIVE_HANDLE) {
                            check(monitor && preview)
                            answer(little(ByteArray(12)).putInt(FUJI_LIVE).putShort(0x3801)
                                .putShort(0).putInt(liveImage().size).array())
                        } else {
                            check(handle in 1..occupied())
                            val i = removed + handle - 1
                            val info = little(ByteArray(52)).apply {
                                putInt(0, FUJI_STILLS)
                                putShort(4, 0x3801)
                                putInt(8, images[i].size)
                                putShort(12, 0x3801)
                                putShort(42, 7)
                            }
                            answer(info.array() + text(name(i)) + text("20251201T120000") + ByteArray(2))
                        }
                    }
                    Op.OBJECT -> {
                        if (request.getInt(12) == FUJI_LIVE_HANDLE) {
                            check(monitor && preview && liveReads == liveClears)
                            liveReads++
                            answer(liveImage())
                        } else {
                            check(!preview && request.getInt(12) == 1 && occupied() > 0)
                            reads++
                            answer(images[removed])
                        }
                    }
                    Op.DELETE -> {
                        check(media == desired)
                        if (request.getInt(12) == FUJI_LIVE_HANDLE) {
                            check(monitor && preview && liveReads == liveClears + 1 && request.getInt(16) == 0)
                            frames++
                            liveClears++
                            replies.add(container(3, 0x2001))
                            return
                        }
                        check(!preview && retiring == 0)
                        check(data.size == 20 && request.getInt(12) == 1 && request.getInt(16) == 0)
                        check(occupied() > 0 && reads == 2 * (removed + 1))
                        val phone = checkNotNull(hub.received.value).photo
                        check(phone.original == name(removed) && phone.sourceCheck == SOURCE_VERIFIED)
                        assertArrayEquals(images[removed], resolver.openInputStream(Uri.parse(phone.uri))!!.use { it.readBytes() })
                        removed++
                        // The next capture immediately fills the freed slot. The list of
                        // handle numbers can stay identical for two entire buffer lengths.
                        if (occupied() == 12) events.add(CameraEvent(0x4002, 12))
                    }
                    else -> error("unexpected operation")
                }
                replies.add(container(3, 0x2001))
            }
            override fun receive(data: ByteArray, length: Int): Int {
                val next = replies.removeFirst()
                check(next.size <= length)
                next.copyInto(data)
                return next.size
            }
        }
        val consent = Consent(target, monitor = monitor, previewCleanup = monitor, releaseStills = true)
        val pipe = PtpPipe(wire, consent, trace = messages::add)
        pipe.open()
        if (consent.requestsSettings) {
            pipe.applyXt5Preferences(XT5_TETHER_PID, device, ramCamera().copy(mediaRecord = media)) { true }
            consent.verifySettings(ramCamera().copy(mediaRecord = media), reopened = false)
        }
        val port = object : Fixture(remote("UNUSED.JPG", 1), { _, _ -> error("unexpected stream") }) {
            override var info = ramCamera().copy(operations = ops, mediaRecord = media,
                stores = ramCamera().stores + if (monitor) listOf(Store(FUJI_LIVE, "Live", null, null, live = true)) else emptyList())
            override val viewfinder = pipe.xt5Viewfinder(XT5_TETHER_PID, device, info) { info }
            override val stillRelease = checkNotNull(pipe.xt5StillRelease(XT5_TETHER_PID, device, info) { info })
            override fun handles(): IntArray {
                val list = PtpData(pipe.data(Op.HANDLES, FUJI_STILLS, 0, 0)).stillHandles()
                info = info.copy(bufferFree = PtpData(pipe.data(Op.PROP, Fuji.FREE)).scalar())
                return list
            }
            override fun inspect(handle: Int) = PtpData(pipe.data(Op.INFO, handle)).photo("test", handle)
            override suspend fun stream(photo: RemotePhoto, sink: Sink) = pipe.objectStream(photo.handle, photo.bytes, sink)
            override suspend fun event(waitMs: Long): CameraEvent? {
                if (monitor) {
                    if (!preview || frames < 2 || occupied() != 0 || removed == images.size) return null
                    exposed = removed + 12
                } else {
                    if (started) return events.removeFirstOrNull()
                    exposed = images.size
                }
                started = true
                return CameraEvent(0x4002, 1)
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            val end = withTimeout(60000) { hub.state.first {
                it.transferIssue != null || (it.camera?.releasedFiles == images.size && it.total == 0)
            } }
            assertNull(end.transferIssue)
            if (monitor) {
                withTimeout(5000) { hub.live.first { it.jpeg != null } }
                assertEquals(4, starts)
                assertEquals(15, stopRefusals)
                assertTrue(liveClears >= 10)
            }
            assertEquals(desired, end.camera?.mediaRecord)
            assertEquals(if (consent.requestsSettings) 1 else 0, settingWrites)
            assertEquals(if (consent.requestsSettings) 2 + images.size else 0, mediaReads)
            assertEquals(12, end.camera?.bufferFree)
            assertEquals(36, removed)
            assertEquals(72, reads)
            assertEquals(36, messages.count { "AssociationType=0x0007" in it })
            assertEquals(36, messages.count { it == tr(R.string.trace_still_accepted) })
            assertEquals(36, dao.photos().first().size)
            assertTrue(dao.tasks().first().isEmpty())
            assertTrue(dao.pending().isEmpty())
        } finally { worker.cancelAndJoin(); session.close(); pipe.close() }
    }

    @Test fun matchingDigestsAloneCannotReleaseAFileWithTheWrongImageHeader() = runBlocking {
        val invalid = ByteArray(1024) { it.toByte() }
        val p = remote("INVALID.JPG", invalid.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801)
        val port = object : Fixture(p, { sink, _ -> sink(invalid, 0, invalid.size) }) { override val info = ramCamera() }
        val saved = copy(port)
        assertEquals(SOURCE_VERIFIED, saved.photo.sourceCheck)
        val failure = runCatching { store.verifiedPublished(saved, p) }.exceptionOrNull()
        assertEquals(context.getString(R.string.still_header_mismatch), (failure as? LinkError)?.detail)
        assertArrayEquals(invalid, resolver.openInputStream(Uri.parse(saved.photo.uri))!!.use { it.readBytes() })
    }

    @Test fun twelveOccupiedSlotsRecoverAndAcceptMoreShotsEvenWhenFujiRenumbersTheQueue() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val saved = opts.copy(mode = Mode.TETHER, auto = false, tetherRule = Selection.MANUAL,
            filter = Filter.RAF, readBackSource = false)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(saved), {})
        val session = SessionQueue("burst", Mode.TETHER, releaseRequested = true)
        val data = (1..14).associate { "SHOT$it.JPG" to jpeg(0xff010000.toInt() + it * 0x080500) }
        val pending = ArrayDeque<String>()
        val batches = Channel<List<String>>(Channel.UNLIMITED)
        val released = mutableListOf<String>()
        val slots = mutableSetOf<Int>()
        val port = object : Fixture(remote("SHOT1.JPG", 1), { _, _ -> error("unexpected stream") }) {
            override val viewfinder: LiveSource get() = error("photos only")
            override val info get() = ramCamera(12 - pending.size)
            override fun handles(): IntArray {
                slots.add(info.bufferFree!!)
                return IntArray(pending.size) { it + 1 }
            }
            override fun inspect(handle: Int): RemotePhoto {
                val name = pending[handle - 1]
                return remote(name, data.getValue(name).size.toLong(), handle).copy(storage = FUJI_STILLS, format = 0x3801)
            }
            override suspend fun event(waitMs: Long): CameraEvent? {
                val next = batches.tryReceive().getOrNull() ?: return null
                pending.addAll(next)
                return CameraEvent(0x400d, null)
            }
            override suspend fun stream(photo: RemotePhoto, sink: Sink) {
                reads++
                val bytes = data.getValue(photo.name)
                sink(bytes, 0, bytes.size)
            }
            override val stillRelease = StillRelease { p, active ->
                check(active() && p == inspect(p.handle))
                val phone = checkNotNull(hub.received.value).photo
                check(phone.original == p.name && phone.sourceCheck == SOURCE_VERIFIED)
                assertArrayEquals(data.getValue(p.name), resolver.openInputStream(Uri.parse(phone.uri))!!.use { it.readBytes() })
                check(reads == 2 * (released.size + 1))
                released.add(pending.removeAt(p.handle - 1))
                true
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(5000) { hub.state.first { it.phase == Phase.READY } }
            for (batch in listOf(data.keys.take(12), data.keys.drop(12))) {
                batches.send(batch)
                withTimeout(25000) {
                    hub.state.first { it.camera?.bufferFree == 12 - batch.size }
                    hub.state.first { it.camera?.bufferFree == 12 && it.total == 0 }
                }
            }
            assertEquals((0..12).toSet(), slots)
            assertEquals(14, released.size)
            assertEquals(14, hub.state.value.camera?.releasedFiles)
            assertEquals(data.keys, released.toSet())
            assertEquals(14, dao.photos().first().size)
            assertNull(hub.state.value.transferIssue)
            assertTrue(dao.tasks().first().isEmpty())
            assertEquals(saved, runtime.settings.value)
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun monitorDrainsRafAndPreviouslyDeniedJpegOnReusedHandleBeforeRestarting() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        hub.monitoring.value = true
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER,
            filter = Filter.JPEG, readBackSource = false)), {})
        val session = SessionQueue("pair", Mode.TETHER, monitorRequested = true, releaseRequested = true)
        val jpeg = jpeg(0xff754311.toInt())
        val raw = ByteArray(65536) { it.toByte() }.also { "FUJIFILMCCD-RAW ".toByteArray().copyInto(it) }
        val captured = MutableStateFlow(false)
        val resumed = CompletableDeferred<Unit>()
        val released = mutableListOf<String>()
        val interruptedBy = mutableListOf<String>()
        var denied = 0
        var watching = false
        val port = object : Fixture(remote("PAIR.RAF", raw.size.toLong()).copy(storage = FUJI_STILLS, format = 0xb103),
            { _, _ -> error("unexpected stream") }) {
            override val info = ramCamera()
            override fun handles() = if (!captured.value) intArrayOf() else IntArray(2 - released.size) { it + 1 }
            override fun inspect(handle: Int): RemotePhoto {
                if (handle == 2) {
                    denied++
                    throw PtpRefused(Op.INFO, 0x200f)
                }
                return if (released.isEmpty()) photo else photo.copy(name = "PAIR.JPG", bytes = jpeg.size.toLong(), format = 0x3801)
            }
            override suspend fun stream(photo: RemotePhoto, sink: Sink) {
                check(!watching && hub.live.value.jpeg == null)
                reads++
                val bytes = if (photo.name.endsWith("RAF")) raw else jpeg
                sink(bytes, 0, bytes.size)
            }
            override val stillRelease = StillRelease { p, active ->
                check(active() && !watching && p.handle == 1 && p == inspect(1))
                check(reads == (released.size + 1) * 2)
                released.add(p.name)
            }
            override val viewfinder = object : LiveSource {
                override fun read(): ByteArray {
                    if (reads != 0) {
                        check(released.size == 2 && reads == 4)
                        resumed.complete(Unit)
                    }
                    watching = true
                    return jpeg
                }
                override fun stopForCapture(photo: RemotePhoto) {
                    interruptedBy.add(photo.name)
                    stop()
                }
                override fun stop() { watching = false }
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(5000) { hub.live.first { it.jpeg != null } }
            captured.value = true
            withTimeout(10000) { resumed.await() }
            assertTrue(denied > 0)
            assertEquals(listOf("PAIR.RAF"), interruptedBy)
            assertEquals(listOf("PAIR.RAF", "PAIR.JPG"), released)
            assertEquals(2, hub.state.value.camera?.releasedFiles)
            assertEquals(2, dao.photos().first().size)
            assertTrue(dao.tasks().first().isEmpty())
            assertNull(hub.state.value.transferIssue)
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun baselineAndUnconfirmedSourceNeverTriggerReleaseEvenWithLateEventsAndSavedFiles() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val session = SessionQueue("test", Mode.TETHER, releaseRequested = true)
        val shots = listOf(jpeg(0xff115533.toInt()), jpeg(0xff441199.toInt()))
        val old = remote("OLD.JPG", shots[0].size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801)
        val next = old.copy(name = "NEXT.JPG", handle = 2, bytes = shots[1].size.toLong())
        val events = Channel<CameraEvent>(Channel.UNLIMITED)
        var both = false
        val port = object : Fixture(old, { _, _ -> error("unexpected stream") }) {
            override val info = ramCamera(1)
            override fun handles() = if (both) intArrayOf(1, 2) else intArrayOf(1)
            override fun inspect(handle: Int) = if (handle == 1) old else next
            override suspend fun event(waitMs: Long) = events.tryReceive().getOrNull()?.also { if (it.handle == 2) both = true }
            override suspend fun stream(photo: RemotePhoto, sink: Sink) {
                val bytes = shots[photo.handle - 1]
                sink(bytes, 0, bytes.size)
            }
            override suspend fun reread(photo: RemotePhoto, sink: Sink) {
                if (photo == next) throw PtpRefused(Op.OBJECT, 0x2019)
                stream(photo, sink)
            }
            override val stillRelease = StillRelease { _, _ -> throw AssertionError("unverified or baseline release") }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(5000) { hub.state.first { it.phase == Phase.READY } }
            events.send(CameraEvent(0x4002, 1))
            withTimeout(5000) { hub.received.first { it?.photo?.original == old.name } }
            events.send(CameraEvent(0x4002, 2))
            withTimeout(5000) { hub.state.first { it.transferIssue == context.getString(R.string.still_retained) } }
            assertEquals(SOURCE_BUSY, hub.received.value?.photo?.sourceCheck)
            assertEquals(2, dao.photos().first().size)
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun resetDuringRereadRevokesReleaseEvenWhenCaptureCompleteWasQueuedFirst() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val session = SessionQueue("reset", Mode.TETHER, releaseRequested = true)
        val bytes = jpeg(0xff558812.toInt())
        val events = ArrayDeque<CameraEvent>()
        val port = object : Fixture(remote("RESET.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801),
            { sink, pass ->
                sink(bytes, 0, bytes.size)
                if (pass == 2) {
                    events.add(CameraEvent(0x400d, null))
                    events.add(CameraEvent(0x400b, null))
                }
            }) {
            override val info = ramCamera()
            var exposed = false
            override fun handles() = if (exposed) intArrayOf(1) else intArrayOf()
            override suspend fun event(waitMs: Long): CameraEvent? {
                if (exposed) return events.removeFirstOrNull()
                exposed = true
                return CameraEvent(0x4009, 1)
            }
            override val stillRelease = StillRelease { _, _ -> throw AssertionError("release after reset") }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(7000) { hub.state.first { it.transferIssue != null && it.camera?.releaseStills == false } }
            assertEquals(2, port.reads)
            assertEquals(SOURCE_VERIFIED, dao.photos().first().single().sourceCheck)
            assertTrue(dao.tasks().first().isEmpty())
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun busySourceCanRecoverWithoutRepeatingTheFirstTransfer() = runBlocking {
        val bytes = jpeg(0xff005522.toInt())
        val photo = remote("BUSY.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801)
        val port = object : Fixture(photo, { sink, pass ->
            if (pass == 2) throw PtpRefused(Op.OBJECT, 0x2019)
            if (pass == 3) throw PtpRefused(Op.OBJECT, 0xa002)
            sink(bytes, 0, bytes.size)
        }) {
            override val info = ramCamera()
            override val stillRelease = StillRelease { _, _ -> error("Only the transfer engine may release") }
        }
        val saved = copy(port)
        assertEquals(4, port.reads)
        assertEquals(SOURCE_VERIFIED, saved.photo.sourceCheck)
        assertTrue(store.verifiedPublished(saved, photo))
        assertEquals(1, dao.photos().first().size)
    }

    @Test fun partialBusyRereadIsNeverSplicedOrRetriedForRelease() = runBlocking {
        val bytes = jpeg(0xff085522.toInt())
        val photo = remote("PARTIAL.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801)
        val port = object : Fixture(photo, { sink, pass ->
            sink(bytes, 0, if (pass == 1) bytes.size else 127)
            if (pass == 2) throw PtpRefused(Op.OBJECT, 0xa001)
        }) {
            override val info = ramCamera()
            override val stillRelease = StillRelease { _, _ -> error("Unverified source") }
        }
        val saved = copy(port)
        assertEquals(2, port.reads)
        assertEquals(SOURCE_BUSY, saved.photo.sourceCheck)
        assertFalse(store.verifiedPublished(saved, photo))
    }

    @Test fun pauseDuringSaveRechecksBothCopiesThenReleasesOnce() = pausedTransfer()
    @Test fun replacedRamBytesDuringPauseBlockReleaseEvenWithUnchangedObjectInfo() = pausedTransfer(replaceRam = true)
    @Test fun replacedPhoneBytesDuringPauseBlockReleaseEvenWithUnchangedSize() = pausedTransfer(replacePhone = true)

    private fun pausedTransfer(replaceRam: Boolean = false, replacePhone: Boolean = false) = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val session = SessionQueue("paused", Mode.TETHER, releaseRequested = true)
        val bytes = jpeg(0xff887755.toInt())
        val changed = bytes.copyOf().apply { this[lastIndex / 2]++ }
        val waiting = CompletableDeferred<Unit>()
        var releases = 0
        val port = object : Fixture(remote("PAUSE.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801),
            { sink, pass ->
                sink(if (replaceRam && pass > 2) changed else bytes, 0, bytes.size)
                if (pass == 2) hub.paused.value = true
            }) {
            override val info = ramCamera()
            var exposed = false
            override fun handles() = if (exposed && releases == 0) intArrayOf(1) else intArrayOf()
            override suspend fun event(waitMs: Long): CameraEvent? {
                if (hub.paused.value && hub.received.value != null && waitMs == 50L) waiting.complete(Unit)
                if (exposed) return null
                exposed = true
                return CameraEvent(0x400d, null)
            }
            override val stillRelease = StillRelease { p, active ->
                check(active() && p == photo && reads == 3)
                releases++
                true
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(7000) { waiting.await() }
            assertEquals(0, releases)
            assertEquals(2, port.reads)
            val saved = dao.photos().first().single()
            if (replacePhone) resolver.openOutputStream(Uri.parse(saved.uri), "wt")!!.use { it.write(changed) }
            hub.paused.value = false
            val end = withTimeout(7000) { hub.state.first { it.transferIssue != null || it.camera?.releasedFiles == 1 } }
            assertEquals(3, port.reads)
            assertEquals(if (replaceRam || replacePhone) 0 else 1, releases)
            assertEquals(replaceRam || replacePhone, end.transferIssue != null)
            assertTrue(dao.tasks().first().isEmpty())
            assertEquals(1, dao.photos().first().size)
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun phoneOnlyLiveMonitorOverridesManualFilterWithoutGrantingRamRelease() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val preferences = opts.copy(mode = Mode.TETHER, auto = false, tetherRule = Selection.MANUAL,
            filter = Filter.RAF, readBackSource = false)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(preferences), {})
        val session = SessionQueue("phone", Mode.TETHER, monitorRequested = true, recording = RecordingTarget.PHONE_ONLY)
        val bytes = jpeg(0xff881144.toInt())
        val port = object : Fixture(remote("PHONE.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801),
            { sink, _ -> sink(bytes, 0, bytes.size) }) {
            override val info = ramCamera().copy(mediaRecord = 4)
            override val stillRelease = StillRelease { _, _ -> throw AssertionError("No RAM cleanup consent") }
            var exposed = false
            override fun handles() = if (exposed) intArrayOf(1) else intArrayOf()
            override suspend fun event(waitMs: Long): CameraEvent? {
                if (exposed) return null
                exposed = true
                return CameraEvent(0x400d, null)
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(7000) { hub.received.first { it != null } }
            assertTrue(hub.state.value.verifiedTransfer)
            assertEquals(false, hub.state.value.camera?.releaseStills)
            assertNull(hub.state.value.transferIssue)
            assertEquals(SOURCE_VERIFIED, dao.photos().first().single().sourceCheck)
            assertEquals(2, port.reads)
            assertEquals(preferences, runtime.settings.value)
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun firstCameraProblemsSurviveLargeBurstsWithoutExpandingTheVisibleLog() {
        val diag = Diagnostics()
        diag.beginConnection()
        diag.note("Live · ObjectFormat=0x3801 ProtectionStatus=0x0000")
        diag.note("0x1018 → 0xA002")
        diag.firstProblem(Diagnostics.Area.LIVE, "Live halted")
        diag.firstProblem(Diagnostics.Area.LIVE, "Later fault")
        diag.firstProblem(Diagnostics.Area.STILL, "Release halted")
        diag.beginConnection()
        repeat(1650) { diag.note("PTP $it") }
        assertEquals(480, diag.log.value.size)
        assertTrue(diag.log.value.first().endsWith("PTP 1649"))
        val log = diag.export(LinkState())
        assertTrue(log.contains("0x1018 → 0xA002"))
        assertTrue(log.contains("Live halted"))
        assertTrue(log.contains("Release halted"))
        assertFalse(log.contains("Later fault"))
        assertFalse(log.contains("PTP 49\n"))
        assertTrue(log.contains("PTP 50\n"))
    }

    @Test fun changedCardSettingWarnsAndKeepsNewOriginalWithoutReleasingRam() = checkRecordingChange(4)

    @Test fun unreadableCardSettingRetainsOriginalAndDoesNotClaimCameraChangedIt() = checkRecordingChange(null)

    private fun checkRecordingChange(actual: Int?) = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts), {})
        val session = SessionQueue("card", Mode.TETHER, releaseRequested = true, recording = RecordingTarget.PHONE_AND_CARD)
        val bytes = jpeg(0xff998877.toInt())
        val port = object : Fixture(remote("CARD.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801),
            { sink, _ -> sink(bytes, 0, bytes.size) }) {
            override var info = ramCamera().copy(mediaRecord = 1)
            override val stillRelease = StillRelease { _, _ -> throw AssertionError("Recording target changed") }
            override fun refresh(): CameraInfo {
                info = info.copy(mediaRecord = actual)
                return info
            }
            override fun handles() = if (info.mediaRecord == actual) intArrayOf(1) else intArrayOf()
            var reported = false
            override suspend fun event(waitMs: Long): CameraEvent? {
                if (reported) return null
                reported = true
                return CameraEvent(0x4006, Fuji.MEDIA)
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(7000) { hub.received.first { it != null } }
            assertEquals(actual, hub.state.value.camera?.mediaRecord)
            assertEquals(false, hub.state.value.camera?.releaseStills)
            val expected = if (actual == null) context.getString(R.string.usb_cannot_confirm_property, Fuji.MEDIA.hex())
                else context.getString(R.string.usb_requested_setting_not_kept)
            assertEquals(expected, hub.state.value.transferIssue)
            assertEquals(SOURCE_VERIFIED, dao.photos().first().single().sourceCheck)
            assertEquals(2, port.reads)
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun unconfirmedRamKeepsAutoTransferAndRereadsWhileWithholdingRelease() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val preferences = opts.copy(mode = Mode.TETHER, auto = false, filter = Filter.RAF, readBackSource = false)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(preferences), {})
        val session = SessionQueue("read-only", Mode.TETHER, monitorRequested = true, releaseRequested = true)
        val bytes = jpeg(0xff441183.toInt())
        val port = object : Fixture(remote("HOLD.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801),
            { sink, _ -> sink(bytes, 0, bytes.size) }) {
            override val info = ramCamera().copy(stores = listOf(Store(FUJI_STILLS, "", null, null, volatile = true)))
            var exposed = false
            override fun handles() = if (exposed) intArrayOf(1) else intArrayOf()
            override suspend fun event(waitMs: Long): CameraEvent? {
                if (exposed) return null
                exposed = true
                return CameraEvent(0x400d, null)
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(7000) { hub.received.first { it != null } }
            assertTrue(hub.state.value.verifiedTransfer)
            assertEquals(false, hub.state.value.camera?.releaseStills)
            assertEquals(context.getString(R.string.still_not_available), hub.state.value.transferIssue)
            assertEquals(SOURCE_VERIFIED, dao.photos().first().single().sourceCheck)
            assertEquals(2, port.reads)
            assertEquals(preferences, runtime.settings.value)
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun releaseRefusalNeverRequeuesPublishedFileOrRepeatsDelete() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val session = SessionQueue("test", Mode.TETHER, releaseRequested = true)
        val bytes = jpeg(0xff441155.toInt())
        var requested = 0
        val port = object : Fixture(remote("SHOT.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801),
            { sink, _ -> sink(bytes, 0, bytes.size) }) {
            override val info = ramCamera()
            var scans = 0
            override fun handles() = if (++scans == 1) intArrayOf() else intArrayOf(1)
            override val stillRelease = StillRelease { _, _ ->
                requested++
                throw PtpRefused(Op.DELETE, 0x2019)
            }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(7000) { hub.state.first { it.transferIssue != null && it.camera?.releaseStills == false } }
            assertEquals(1, requested)
            assertEquals(2, port.reads)
            assertEquals(1, dao.photos().first().size)
            assertTrue(dao.tasks().first().isEmpty())
            assertNotNull(hub.received.value)
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun acknowledgedButUnchangedBufferStopsWithoutReplayingDeleteOrInventingSpace() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val session = SessionQueue("test", Mode.TETHER, releaseRequested = true)
        val bytes = jpeg(0xff551143.toInt())
        var requested = 0
        val port = object : Fixture(remote("STUCK.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801),
            { sink, _ -> sink(bytes, 0, bytes.size) }) {
            override val info = ramCamera(0)
            var scans = 0
            override fun handles() = if (++scans == 1) intArrayOf() else intArrayOf(1)
            override val stillRelease = StillRelease { _, _ -> requested++; true }
        }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            withTimeout(8000) { hub.state.first { it.transferIssue == context.getString(R.string.still_still_present) } }
            assertEquals(1, requested)
            assertEquals(0, hub.state.value.camera?.bufferFree)
            assertEquals(0, hub.state.value.camera?.releasedFiles)
            assertEquals(2, port.reads)
            assertTrue(dao.tasks().first().isEmpty())
        } finally { worker.cancelAndJoin(); session.close() }
    }

    @Test fun safeDisconnectDuringSourceRereadSavesTheShotWithoutIssuingRelease() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val session = SessionQueue("test", Mode.TETHER, releaseRequested = true)
        val bytes = jpeg(0xff111144.toInt())
        val port = object : Fixture(remote("CLOSE.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801),
            { sink, read ->
                sink(bytes, 0, bytes.size)
                if (read == 2) session.close()
            }) {
            override val info = ramCamera()
            var scans = 0
            override fun handles() = if (++scans == 1) intArrayOf() else intArrayOf(1)
            override val stillRelease = StillRelease { _, _ -> throw AssertionError("release during close") }
        }
        val result = runCatching { withTimeout(6000) { TransferEngine(runtime, session, port, {}, {}).run() } }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(session.closed)
        assertEquals(2, port.reads)
        assertEquals(SOURCE_VERIFIED, dao.photos().first().single().sourceCheck)
        assertTrue(dao.tasks().first().isEmpty())
    }

    @Test fun releaseRequiresFreshPublishedBytesEvenIfAnOlderCopyOrJournalWasVerified() = runBlocking {
        val bytes = jpeg(0xffa14345.toInt())
        val p = remote("VERIFY.JPG", bytes.size.toLong()).copy(storage = FUJI_STILLS, format = 0x3801)
        val port = object : Fixture(p, { sink, _ -> sink(bytes, 0, bytes.size) }) { override val info = ramCamera() }
        val saved = copy(port)
        assertTrue(store.verifiedPublished(saved, p))
        assertFalse(store.verifiedPublished(saved.copy(verifiedCapture = null), p))
        assertFalse(store.verifiedPublished(saved, p.copy(handle = 9)))
        val duplicate = copy(port)
        assertFalse(duplicate.fresh)
        assertFalse(store.verifiedPublished(duplicate, p))
        resolver.openOutputStream(Uri.parse(saved.photo.uri), "wt")!!.use { it.write(ByteArray(bytes.size)) }
        assertFalse(store.verifiedPublished(saved, p))
    }

    @Test fun transportRetryKeepsObservedVolatileShotWithoutImportingOldBaseline() = runBlocking {
        val jpg = jpeg(0xff886633.toInt())
        val entry = remote("NEW.JPG", jpg.size.toLong())
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val session = SessionQueue("test", Mode.TETHER, false)
        val port = object : Fixture(entry, { sink, _ -> sink(jpg, 0, jpg.size) }) {
            override val info = super.info.copy(isFuji = true, usbMode = 5,
                stores = listOf(Store(3, "Still", null, null, volatile = true)))
            var scans = 0
            var interrupted = false
            override fun handles() = if (++scans == 1) intArrayOf(2) else intArrayOf(2, entry.handle)
            override fun inspect(handle: Int): RemotePhoto {
                if (handle == 2) return entry.copy(handle = 2, name = "OLD.JPG")
                if (!interrupted) {
                    interrupted = true
                    throw TransportLost("interrupted before queue commit")
                }
                return entry
            }
        }
        val result = runCatching { withTimeout(5000) { TransferEngine(runtime, session, port, {}, {}).run() } }
        assertTrue(result.exceptionOrNull() is TransportLost)
        hub.state.value = hub.state.value.copy(phase = Phase.RECONNECTING)
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
        try {
            val saved = withTimeout(8000) { hub.received.first { it != null } }!!
            assertEquals(entry.name, saved.photo.original)
            assertEquals(2, port.reads)
            assertEquals(1, dao.photos().first().size)
            assertTrue(session.pendingCaptures.isEmpty())
        } finally {
            worker.cancelAndJoin()
            session.close()
        }
    }

    @Test fun reopenNeverPromotesOldCardFilesOrHandlesFromAnotherCamera() = runBlocking {
        val baseline = remote("EXISTING.JPG", 512)
        for (otherCamera in listOf(false, true)) {
            val hub = LinkHub(context as Fujilink)
            val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
            val session = SessionQueue("test", Mode.TETHER, false)
            session.pendingCamera = if (otherCamera) "other-camera" else baseline.camera
            session.pendingCaptures.add(baseline.handle)
            val port = object : Fixture(baseline, { _, _ -> error("baseline file must not be read") }) {
                override val info = super.info.copy(isFuji = true, usbMode = 5,
                    stores = listOf(Store(3, "Still", null, null, volatile = otherCamera)))
            }
            val worker = launch(Dispatchers.IO) { TransferEngine(runtime, session, port, {}, {}).run() }
            try {
                withTimeout(5000) { hub.state.first { it.phase == Phase.READY } }
                assertTrue(session.pendingCaptures.isEmpty())
                assertEquals(0, dao.queuedCount().first())
                assertEquals(0, port.reads)
                assertNull(hub.received.value)
            } finally {
                worker.cancelAndJoin()
                session.close()
            }
        }
    }

    @Test fun refusalCannotPublishAnUnconfirmedFirstReadOrAnUnverifiedCardCopy() = runBlocking {
        val original = jpeg(0xff444455.toInt())
        for (code in listOf(0x2009, 0xa001, 0xa002)) {
            for (pass in 1..2) {
                val p = remote("REFUSED${code}_$pass.JPG", original.size.toLong(), code + pass)
                val port = object : Fixture(p, { sink, n ->
                    sink(original, 0, original.size)
                    if (n == pass) throw PtpRefused(Op.OBJECT, code)
                }) {
                    override val info = super.info.copy(stores = listOf(Store(3, "Still", null, null, volatile = pass == 1)))
                }
                assertTrue(runCatching { copy(port) }.exceptionOrNull() is PtpRefused)
                assertEquals(pass, port.reads)
                assertTrue(dao.photos().first().isEmpty())
                assertTrue(dao.pending().isEmpty())
                assertTrue(testRows().isEmpty())
            }
        }
    }

    @Test fun temporarySecondReadRefusalPreservesOnlyMatchingVolatileCopy() = runBlocking {
        for (code in listOf(0x2009, 0xa001, 0xa002)) {
            val original = jpeg(0xffa00000.toInt() + code)
            val port = object : Fixture(remote("DSCF$code.JPG", original.size.toLong(), code), { sink, n ->
                if (n == 2) throw PtpRefused(Op.OBJECT, code)
                sink(original, 0, original.size)
            }) {
                override val info = super.info.copy(isFuji = true, usbMode = 5,
                    stores = listOf(Store(3, "Still", null, null, volatile = true)))
            }
            val saved = copy(port, opts.copy(mode = Mode.TETHER, useViewfinder = false)).photo
            assertEquals(2, port.reads)
            assertEquals(if (code == 0x2009) SOURCE_UNAVAILABLE else SOURCE_BUSY, saved.sourceCheck)
            assertArrayEquals(original, resolver.openInputStream(Uri.parse(saved.uri))!!.use { it.readBytes() })
        }
        assertEquals(3, testRows().size)
        assertEquals(0, dao.queuedCount().first())
        val bad = object : Fixture(remote("BAD.RAF", 8192), { sink, pass ->
            sink(ByteArray(8192) { pass.toByte() }, 0, 8192)
            if (pass == 2) throw PtpRefused(Op.OBJECT, 0xa002)
        }) {
            override val info = super.info.copy(stores = listOf(Store(3, "Still", null, null, volatile = true)))
        }
        assertTrue(runCatching { copy(bad) }.exceptionOrNull() is IntegrityError)
        assertEquals(3, testRows().size)
    }

    @Test fun volatileSourceLostOnSecondReadKeepsOnlyVerifiedFirstCopy() = runBlocking {
        val original = ByteArray(64 * 1024) { it.toByte() }
        val port = object : Fixture(remote("DSCF1030.RAF", original.size.toLong()), { sink, n ->
            if (n == 2) throw TransportLost("断线")
            sink(original, 0, original.size)
        }) {
            override val info = super.info.copy(stores = listOf(Store(3, "Still", null, null, volatile = true)))
        }
        val result = copy(port)
        assertEquals("源已断开，未完成复读", result.photo.sourceCheck)
        assertArrayEquals(original, resolver.openInputStream(Uri.parse(result.photo.uri))!!.use { it.readBytes() })
        assertEquals(1, dao.importedSince(0).first())
        assertEquals(0, dao.queuedCount().first())
        assertEquals(result.photo, dao.newest().first())
    }

    @Test fun lostFinalResponseCannotHideAConflictingCompleteReread() = runBlocking {
        val payload = ByteArray(2 * 1024 * 1024 + 7) { (it * 3).toByte() }
        val port = object : Fixture(remote("LAST.RAF", payload.size.toLong()), { sink, pass ->
            if (pass == 2) payload[payload.lastIndex]++
            sink(payload, 0, payload.size)
            if (pass == 2) throw TransportLost("PTP response lost")
        }) {
            override val info = super.info.copy(stores = listOf(Store(3, "Still", null, null, volatile = true)))
        }
        val problem = runCatching { copy(port) }.exceptionOrNull()
        assertTrue(problem is IntegrityError)
        assertEquals(2, port.reads)
        assertTrue(dao.photos().first().isEmpty())
        assertEquals(1, dao.queuedCount().first())
        assertTrue(dao.pending().isEmpty())
        assertTrue(testRows().isEmpty())
    }

    @Test fun conflictingPrefixOnInterruptedRereadIsNeverPublishedAndDisablesPrefetch() = runBlocking {
        for (n in listOf(3, 300_013, 1024 * 1024 + 13)) {
            val data = ByteArray(1024 * 1024 + 37) { it.toByte() }
            val port = object : Fixture(remote("PART$n.RAF", data.size.toLong()), { sink, _ ->
                sink(data, 0, data.size)
            }) {
                override val info = super.info.copy(stores = listOf(Store(3, "Still", null, null, volatile = true)))
                var disabled = false
                override suspend fun reread(photo: RemotePhoto, sink: Sink) {
                    data[n - 1]++
                    sink(data, 0, n)
                    throw TransportLost("test")
                }
                override fun disableReadAhead() { disabled = true }
            }
            assertTrue(runCatching { copy(port) }.exceptionOrNull() is IntegrityError)
            assertTrue(port.disabled)
            assertTrue(dao.photos().first().isEmpty())
            assertTrue(dao.pending().isEmpty())
            assertTrue(testRows().isEmpty())
        }
        assertEquals(3, dao.queuedCount().first())
    }

    @Test fun timingTraceDoesNotIncludeFileNameOrDigestAndSourceCheckRespectsPreference() = runBlocking {
        val messages = mutableListOf<String>()
        store = PhotoStore(resolver, dao, messages::add)
        val port = material("PRIVATE.JPG", jpeg(0xff91d43c.toInt()))
        val photo = copy(port, opts.copy(readBackSource = false)).photo
        assertEquals(1, port.reads)
        assertEquals("未启用源复读", photo.sourceCheck)
        val timingTemplate = context.getString(R.string.trace_reread_timing, 0L, 0L, 0L)
        val timingPattern = Regex(timingTemplate.split("0").joinToString("\\d+") { Regex.escape(it) })
        assertTrue(messages.any { timingPattern.matches(it) })
        assertTrue(messages.none { photo.original in it || photo.sha256 in it || folder in it })
    }

    @Test fun interruptedSecondPassPreservesTheVerifiedOriginalWithoutReportingSourceSuccess() = runBlocking {
        val size = 1024 * 1024 + 37
        for (count in listOf(300_013, size)) {
            val payload = ByteArray(size) { (it + count).toByte() }
            val port = object : Fixture(remote("SOURCE$count.RAF", size.toLong()), { sink, pass ->
                sink(payload, 0, if (pass == 1) size else count)
                if (pass == 2) throw PtpRefused(Op.OBJECT, 0x2019)
            }) {
                override val info = super.info.copy(stores = listOf(Store(3, "Still", null, null, volatile = true)))
            }
            val saved = copy(port).photo
            assertEquals("相机忙，未完成复读", saved.sourceCheck)
            assertArrayEquals(payload, resolver.openInputStream(Uri.parse(saved.uri))!!.use { it.readBytes() })
            assertEquals(2, port.reads)
        }
        assertEquals(2, dao.photos().first().size)
        assertTrue(dao.pending().isEmpty())
        assertEquals(0, dao.queuedCount().first())
    }

    @Test fun missingFirstResponseIsNeverCountedAsACompletedOriginal() = runBlocking {
        val payload = ByteArray(1024 * 1024 + 5)
        val port = object : Fixture(remote("NOACK.RAF", payload.size.toLong()), { sink, _ ->
            sink(payload, 0, payload.size)
            throw TransportLost("PTP response lost")
        }) {
            override val info = super.info.copy(stores = listOf(Store(3, "Still", null, null, volatile = true)))
        }
        assertTrue(runCatching { copy(port) }.exceptionOrNull() is TransportLost)
        assertEquals(1, port.reads)
        assertTrue(dao.photos().first().isEmpty())
        assertEquals(1, dao.queuedCount().first())
        assertTrue(dao.pending().isEmpty())
        assertTrue(testRows().isEmpty())
    }

    @Test fun detachAfterSuccessfulVolatileDownloadFinishesLocalVerification() = runBlocking {
        val data = ByteArray(2 * 1024 * 1024 + 53) { (19 * it).toByte() }
        lateinit var receiving: Job
        val port = object : Fixture(remote("DETACH.RAF", data.size.toLong()), { sink, _ ->
            sink(data, 0, data.size)
            // Detach just as the successful response returns, with a short tail still buffered.
            receiving.cancel()
        }) {
            override val info = super.info.copy(stores = listOf(Store(3, "Still", null, null, volatile = true)))
        }
        receiving = launch(start = CoroutineStart.LAZY) { copy(port) }
        receiving.join()
        assertTrue(receiving.isCancelled)
        val saved = dao.photos().first().single()
        assertEquals("临时源已不可用", saved.sourceCheck)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(data).asHex(), saved.sha256)
        assertArrayEquals(data, resolver.openInputStream(Uri.parse(saved.uri))!!.use { it.readBytes() })
        assertEquals(1, port.reads)
        assertTrue(dao.pending().isEmpty())
        assertEquals(0, dao.queuedCount().first())
    }

    @Test fun abandonedLargeCopyIsInvisibleAndCanRestartCleanly() = runBlocking {
        val data = ByteArray(131_073) { (it * 17).toByte() }
        val size = data.size * 40L
        val reference = MessageDigest.getInstance("SHA-256")
        val port = Fixture(remote("RESTART.RAF", size)) { sink, pass ->
            repeat(40) { i ->
                if (pass == 1 && i == 25) throw TransportLost("USB disconnected")
                data[0] = i.toByte()
                if (pass == 2) reference.update(data)
                sink(data, 0, data.size)
            }
        }
        assertTrue(runCatching { copy(port) }.exceptionOrNull() is TransportLost)
        assertTrue(testRows().isEmpty())
        assertTrue(dao.pending().isEmpty())
        assertEquals(1, dao.queuedCount().first())
        val saved = copy(port).photo
        assertEquals(reference.digest().asHex(), saved.sha256)
        assertEquals(size, saved.bytes)
        assertEquals(3, port.reads)
        assertEquals(1, testRows().size)
        assertEquals(0, dao.queuedCount().first())
        assertTrue(dao.pending().isEmpty())
    }

    @Test fun newOnlyResumesNewCapturesWithoutImportingOldBacklog() = runBlocking {
        val first = remote("OLD.RAF", 8192, 1)
        val second = remote("NEW.RAF", 8192, 2)
        val port = object : Fixture(first, { sink, _ -> sink(ByteArray(8192), 0, 8192) }) {
            override fun handles() = intArrayOf(1, 2)
            override fun inspect(handle: Int) = if (handle == 1) first else second
        }
        dao.enqueue(listOf(TransferTask(first.key(), first, 1, false),
            TransferTask(second.key(), second, 2, false, newCapture = true)))
        val queue = SessionQueue("test", Mode.READER)
        val runtime = TransferRuntime(LinkHub(context as Fujilink), dao, store,
            MutableStateFlow(opts.copy(readerRule = Selection.NEW)), {})
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(10_000) { dao.newest().first { it != null } }
            assertEquals(second.name, dao.newest().first()!!.original)
            assertEquals(first.key(), dao.tasks().first().single().key)
            assertEquals(2, port.reads)
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun fujiHintsRescanReusedHandlesWithoutImportingTheEventParameter() = runBlocking {
        val original = remote("BEFORE.RAF", 8192, 7)
        val current = MutableStateFlow(original)
        val events = Channel<CameraEvent>(Channel.UNLIMITED)
        val changed = java.util.concurrent.atomic.AtomicBoolean()
        val observed = java.util.concurrent.atomic.AtomicBoolean()
        val port = object : Fixture(original, { _, _ -> error("queue should remain paused") }) {
            override val info = super.info.copy(isFuji = true, usbMode = 5, bufferFree = 2,
                stores = listOf(Store(3, "Still", null, null, volatile = true)))
            override fun inspect(handle: Int): RemotePhoto {
                check(handle == 7)
                return current.value
            }
            override suspend fun event(waitMs: Long) = events.tryReceive().getOrNull()
            override fun bufferChanged(): Boolean = changed.getAndSet(false).also { if (it) observed.set(true) }
        }
        val queue = SessionQueue("test", Mode.TETHER)
        val runtime = TransferRuntime(LinkHub(context as Fujilink), dao, store,
            MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        runtime.hub.paused.value = true
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(10_000) { runtime.hub.state.first { it.phase == Phase.READY } }
            assertEquals(context.getString(R.string.notice_buffer_low_engine, 2), runtime.hub.notice.value)
            assertTrue(dao.tasks().first().isEmpty())
            current.value = original.copy(name = "FIRST.RAF")
            events.send(CameraEvent(Fuji.OBJECT_ADDED, 12345))
            val first = withTimeout(10_000) { dao.tasks().first { it.isNotEmpty() } }.single()
            assertTrue(first.newCapture)
            assertEquals("FIRST.RAF", first.remote.name)
            current.value = original.copy(name = "SECOND.RAF")
            changed.set(true)
            val both = withTimeout(10_000) { dao.tasks().first { it.size == 2 } }
            assertTrue(observed.get())
            assertNotNull(both.first().error)
            assertNull(both.last().error)
            assertEquals("SECOND.RAF", both.last().remote.name)
            assertTrue(both.last().newCapture)
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun sameMetadataAfterHandleReuseStillRequiresAnIndependentDigest() = runBlocking {
        val present = MutableStateFlow(false)
        val events = Channel<CameraEvent>(Channel.UNLIMITED)
        val content = MutableStateFlow(1)
        val port = object : Fixture(remote("SAME.RAF", 8192, 7), { sink, _ ->
            sink(ByteArray(8192) { content.value.toByte() }, 0, 8192)
        }) {
            override val info = super.info.copy(isFuji = true, usbMode = 5,
                stores = listOf(Store(3, "Still", null, null, volatile = true)))
            override fun handles() = if (present.value) intArrayOf(7) else intArrayOf()
            override suspend fun event(waitMs: Long) = events.tryReceive().getOrNull()?.also {
                present.value = it.code == 0x4002
            }
        }
        val queue = SessionQueue("test", Mode.TETHER)
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts.copy(mode = Mode.TETHER)), {})
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(15_000) {
                hub.state.first { it.phase == Phase.READY }
                events.send(CameraEvent(0x4002, 7))
                dao.photos().first { it.size == 1 }
                hub.remote.first { it.singleOrNull() == port.photo }
                hub.known.first { port.photo.key() in it }
                events.send(CameraEvent(0x4003, 7))
                hub.remote.first { it.isEmpty() }
                content.value = 2
                events.send(CameraEvent(0x4002, 7))
                dao.photos().first { it.size == 2 }
                content.value = 3
                events.send(CameraEvent(0x4002, 7))
                val saved = dao.photos().first { it.size == 3 }
                assertEquals(3, saved.map { it.sha256 }.distinct().size)
                assertEquals(3, saved.map { it.directory }.distinct().size)
                assertEquals(6, port.reads)
                assertEquals(3, testRows().size)
                assertTrue(dao.pending().isEmpty())
                assertTrue(dao.tasks().first().isEmpty())
            }
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun outOfSpacePausesAndStaysVisibleAfterNoticeClears() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts), {})
        val queue = SessionQueue("test", Mode.READER)
        val port = Fixture(remote("NO_SPACE.RAF", Long.MAX_VALUE)) { _, _ -> error("unexpected read") }
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(10_000) { hub.notice.first { it == NoSpace().detail } }
            hub.notice.value = null
            assertTrue(hub.paused.value)
            assertEquals(NoSpace().detail, hub.state.value.transferIssue)
            assertEquals(1, dao.tasks().first().size)
            assertEquals(0, port.reads)
            assertTrue(testRows().isEmpty())
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun restoredFailureClearsFromMonitorOnlyAfterSuccessfulRetry() = runBlocking {
        val port = material("RETRY.RAF", ByteArray(8192))
        val key = port.photo.key()
        dao.enqueue(listOf(TransferTask(key, port.photo, 1, true, error = "上次校验失败")))
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts), {})
        val queue = SessionQueue("test", Mode.READER)
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(10_000) { hub.state.first { it.phase == Phase.READY } }
            assertTrue(hub.state.value.transferIssue.orEmpty().contains("上次校验失败"))
            queue.commands.send(Command.Retry(key))
            withTimeout(10_000) { hub.received.first { it != null } }
            assertNull(hub.state.value.transferIssue)
            assertTrue(dao.tasks().first().isEmpty())
            assertEquals(2, port.reads)
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun failedTaskCanBeDismissedWithoutTouchingCameraOrPhotos() = runBlocking {
        val port = material("VANISHED.JPG", ByteArray(4096))
        val key = port.photo.key()
        dao.enqueue(listOf(TransferTask(key, port.photo, 1, true, error = "原对象不可用，请在相机图库重新选择")))
        val hub = LinkHub(context as Fujilink)
        val runtime = TransferRuntime(hub, dao, store, MutableStateFlow(opts), {})
        val queue = SessionQueue("test", Mode.READER)
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(10_000) { hub.state.first { it.phase == Phase.READY } }
            assertTrue(hub.state.value.transferIssue.orEmpty().contains("原对象不可用"))
            queue.commands.send(Command.Dismiss(key, 1))
            withTimeout(10_000) { hub.state.first { it.transferIssue == null } }
            assertTrue(dao.tasks().first().isEmpty())
            assertEquals(0, port.reads)
            assertTrue(testRows().isEmpty())
        } finally {
            worker.cancelAndJoin()
            queue.close()
        }
    }

    @Test fun oldDismissCannotRemoveARetriedOrReplacedTask() = runBlocking {
        val p = remote("KEEP.JPG", 4096)
        val task = TransferTask(p.key(), p, 1, true)
        dao.enqueue(listOf(task))
        assertEquals(0, dao.dismissFailed(task.key, 1))
        val next = task.copy(enqueued = 2, error = "中断")
        dao.update(next)
        assertEquals(0, dao.dismissFailed(task.key, 1))
        assertEquals(next, dao.tasks().first().single())
    }

    @Test fun growingCaptureRestartsItsOwnWaitAndNeverDownloadsTheEarlyLength() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val queue = SessionQueue("test", Mode.TETHER)
        val data = ByteArray(1024 * 1024 + 17) { (it * 7).toByte() }
        val first = remote("GROW.RAF", 67)
        val grown = first.copy(bytes = data.size.toLong(), modifiedAt = first.takenAt + 1)
        val options = MutableStateFlow(opts.copy(mode = Mode.TETHER))
        val port = object : Fixture(first, { sink, _ -> sink(data, 0, data.size) }) {
            var eventNo = 0
            var changed = 0L
            override fun handles() = if (eventNo == 0) intArrayOf() else intArrayOf(first.handle)
            override suspend fun event(waitMs: Long): CameraEvent? = when (eventNo++) {
                0 -> CameraEvent(0x4002, first.handle)
                1 -> CameraEvent(0x4007, first.handle)
                else -> null
            }
            override fun inspect(handle: Int): RemotePhoto {
                if (eventNo == 1) return first
                if (changed == 0L) changed = SystemClock.elapsedRealtime()
                return grown
            }
            override suspend fun stream(photo: RemotePhoto, sink: Sink) {
                check(photo == grown && changed > 0 && SystemClock.elapsedRealtime() - changed >= 260)
                super.stream(photo, sink)
            }
        }
        val engine = TransferEngine(TransferRuntime(hub, dao, store, options, {}), queue, port, {}, {})
        val worker = launch(Dispatchers.IO) { engine.run() }
        try {
            val result = withTimeout(10_000) { dao.photos().first { it.isNotEmpty() }.single() }
            assertEquals(grown.bytes, result.bytes)
            assertEquals(2, port.reads)
            assertEquals("源文件复读一致", result.sourceCheck)
            assertArrayEquals(data, resolver.openInputStream(Uri.parse(result.uri))!!.use { it.readBytes() })
            assertTrue(dao.tasks().first().isEmpty())
            assertNull(dao.bySource(first.key()))
            assertEquals(result, dao.bySource(grown.key()))
        } finally {
            queue.close()
            worker.cancelAndJoin()
        }
    }

    @Test fun gracefulStopDuringCopyStillVerifiesCurrentAndLeavesNextQueued() = runBlocking {
        val hub = LinkHub(context as Fujilink)
        val queue = SessionQueue("test", Mode.READER)
        val bytes = ByteArray(1024 * 1024 + 17) { it.toByte() }
        val port = object : Fixture(remote("KEEP.JPG", bytes.size.toLong()), { sink, pass ->
            if (pass == 1) queue.close()
            sink(bytes, 0, bytes.size)
        }) {
            override fun handles() = intArrayOf(1, 2)
            override fun inspect(handle: Int) = if (handle == 1) photo else photo.copy(handle = 2, name = "NEXT.JPG")
        }
        val engine = TransferEngine(TransferRuntime(hub, dao, store, MutableStateFlow(opts), {}), queue, port, {}, {})
        withTimeout(10_000) { launch(Dispatchers.IO) { engine.run() }.join() }
        assertEquals(2, port.reads)
        assertEquals("源文件复读一致", dao.photos().first().single().sourceCheck)
        assertEquals("NEXT.JPG", dao.tasks().first().single().remote.name)
        assertTrue(dao.pending().isEmpty())
    }

    @Test fun noSpaceStopsBeforeAllocationOrCameraRead() {
        val port = Fixture(remote("BIG.RAF", Long.MAX_VALUE)) { _, _ -> error("不应读取") }
        assertThrows(NoSpace::class.java) { runBlocking { copy(port) } }
        assertEquals(0, port.reads)
        assertTrue(testRows().isEmpty())
    }
}
