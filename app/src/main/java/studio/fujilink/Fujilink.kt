package studio.fujilink

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.*
import studio.fujilink.data.Library
import studio.fujilink.data.Preferences
import studio.fujilink.transfer.PhotoStore
import studio.fujilink.usb.Diagnostics
import studio.fujilink.usb.LinkHub

class Fujilink : Application() {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val db by lazy { Room.databaseBuilder(this, Library::class.java, "library.db").build() }
    internal val dao by lazy { db.dao() }
    internal val prefs by lazy { Preferences(this) }
    internal val diagnostic = Diagnostics()
    internal val store by lazy { PhotoStore(contentResolver, dao, diagnostic::note) }
    internal val hub by lazy { LinkHub(this) }
    internal lateinit var recovery: Deferred<Unit>

    override fun onCreate() {
        super.onCreate()
        recovery = scope.async { store.recover() }
        hub.register()
    }
}
