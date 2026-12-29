package studio.fujilink

import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import studio.fujilink.core.*
import studio.fujilink.data.Library
import studio.fujilink.transfer.*
import studio.fujilink.usb.*
import java.io.DataInputStream
import java.security.MessageDigest
import java.util.UUID

/** Local scheduler + MediaStore comparison only. No USB timing or real camera is implied. */
@RunWith(AndroidJUnit4::class)
class BurstTimingTest {
    @Test fun pairedArrivalsThroughPublication() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Fujilink>()
        val resolver = app.contentResolver
        val db = Room.inMemoryDatabaseBuilder(app, Library::class.java).build()
        val dao = db.dao()
        val store = PhotoStore(resolver, dao) {}
        val folder = "FujilinkTest-${UUID.randomUUID()}"
        val options = MutableStateFlow(Options(mode = Mode.TETHER, folder = folder))
        val hub = LinkHub(app)
        val queue = SessionQueue("test", Mode.TETHER)
        val arrivals = Channel<Int>(Channel.UNLIMITED)
        val reads = IntArray(11)
        val firstSeen = LongArray(11)
        val size = 1024 * 1024 + 31
        // The pattern repeats every 256 bytes. Retain one USB block per handle so the
        // test itself fits in a 16 MiB heap even when verifying the last original.
        val blocks = Array(11) { index -> ByteArray(16384) { (it + index).toByte() } }
        val port = object : CameraPort {
            var last = 0
            override val info = CameraInfo("pair", "", "", "", emptySet(), emptySet(),
                listOf(Store(3, "Still", null, null, volatile = true)), usbMode = 5, isFuji = true)
            override fun refresh() = info
            override fun handles() = IntArray(last) { it + 1 }
            override fun inspect(handle: Int): RemotePhoto {
                if (firstSeen[handle] == 0L) firstSeen[handle] = SystemClock.elapsedRealtime()
                val ext = if (handle % 2 == 0) "RAF" else "JPG"
                return RemotePhoto("pair", 3, handle, 0, "FRAME${(handle + 1) / 2}.$ext",
                    size.toLong(), 1_740_000_000_000, 0, 0x3000, 100, 100, 0)
            }
            override fun thumb(photo: RemotePhoto) = null
            override suspend fun event(waitMs: Long): CameraEvent? {
                val handle = arrivals.tryReceive().getOrNull() ?: return null
                last = handle
                return CameraEvent(0x4002, handle)
            }
            override suspend fun stream(photo: RemotePhoto, sink: Sink) {
                val h = photo.handle
                check(SystemClock.elapsedRealtime() - firstSeen[h] >= 260)
                reads[h]++
                val block = blocks[h]
                for (offset in 0 until size step block.size) sink(block, 0, minOf(block.size, size - offset))
            }
            override fun close() {}
        }
        val runtime = TransferRuntime(hub, dao, store, options, {})
        val worker = launch(Dispatchers.IO) { TransferEngine(runtime, queue, port, {}, {}).run() }
        try {
            withTimeout(30_000) {
                hub.state.first { it.phase == Phase.READY }
                val times = mutableListOf<Long>()
                val gaps = mutableListOf<Long>()
                for (pair in 1..5) {
                    val end = pair * 2
                    arrivals.send(end - 1)
                    arrivals.send(end)
                    dao.photos().first { it.size == end }
                    val done = SystemClock.elapsedRealtime()
                    assertEquals(2, reads[end - 1])
                    assertEquals(2, reads[end])
                    if (pair > 1) {
                        times.add(done - firstSeen[end - 1])
                        gaps.add(firstSeen[end] - firstSeen[end - 1])
                    }
                }
                Log.i("FujilinkTest", "Pair timings (no USB) ms=$times, discovery gaps=$gaps")
                val actual = ByteArray(size)
                for (handle in 1..10) {
                    val expected = ByteArray(size) { (it + handle).toByte() }
                    val digest = MessageDigest.getInstance("SHA-256").digest(expected).asHex()
                    val photo = requireNotNull(dao.byHash(digest))
                    assertEquals("源文件复读一致", photo.sourceCheck)
                    DataInputStream(resolver.openInputStream(photo.uri.toUri())!!).use {
                        it.readFully(actual)
                        assertEquals(-1, it.read())
                    }
                    assertArrayEquals(expected, actual)
                }
                assertTrue(dao.pending().isEmpty())
                assertTrue(dao.tasks().first().isEmpty())
            }
        } finally {
            worker.cancelAndJoin()
            queue.close()
            val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            @Suppress("DEPRECATION")
            val rows = MediaStore.setIncludePending(files)
            resolver.delete(rows, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("Pictures/$folder/%"))
            db.close()
        }
    }
}
