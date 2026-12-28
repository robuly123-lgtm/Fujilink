package studio.fujilink

import android.app.Application
import android.content.res.Configuration
import androidx.room.Room
import kotlinx.coroutines.*
import studio.fujilink.core.AppText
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
    // Diagnostics reads localized labels, so create it after AppText is initialized.
    internal val diagnostic by lazy { Diagnostics() }
    internal val store by lazy { PhotoStore(contentResolver, dao, diagnostic::note) }
    internal val hub by lazy { LinkHub(this) }
    internal lateinit var recovery: Deferred<Unit>

    override fun onCreate() {
        super.onCreate()
        AppText.update(this)
        recovery = scope.async { store.recover() }
        hub.register()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppText.update(this)
    }
}
