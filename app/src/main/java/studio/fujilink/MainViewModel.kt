package studio.fujilink

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import studio.fujilink.core.*
import studio.fujilink.data.Photo
import studio.fujilink.data.TransferTask
import studio.fujilink.usb.Command
import studio.fujilink.usb.Consent

internal class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as Fujilink
    private val hub = app.hub
    val link = hub.state.asStateFlow()
    val choosingMode = hub.choosingMode.asStateFlow()
    fun offerModes() = hub.offerModes()
    fun chooseMode(mode: Mode, live: Boolean) {
        openMonitor()
        hub.chooseMode(mode, live)
    }
    val remote = hub.remote.asStateFlow()
    val known = hub.known.asStateFlow()
    val settings = app.prefs.state
    val diagnostics = app.diagnostic
    val progress = hub.progress.asStateFlow()
    val paused = hub.paused.asStateFlow()
    val notice = hub.notice.asStateFlow()
    val latest = hub.showLatest.asStateFlow()
    val live = hub.live.asStateFlow()
    val received = hub.received.asStateFlow()
    val fillCaptures = MutableStateFlow(true)
    private val launches = MutableStateFlow(0)
    val monitorLaunch = launches.asStateFlow()
    fun openMonitor() { launches.update { it + 1 } }
    fun monitoring(visible: Boolean) { hub.monitoring.value = visible }
    fun retryPreview() { hub.previewAttempt.update { it + 1 } }
    // Do not re-materialize the full card queue and local library on every import
    // while the user is only looking at the dashboard.
    val newest = app.dao.newest().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val count = app.dao.queuedCount().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val photos = app.dao.photos().stateIn(viewModelScope, SharingStarted.WhileSubscribed(1000), emptyList())
    val tasks = app.dao.tasks().stateIn(viewModelScope, SharingStarted.WhileSubscribed(1000), emptyList())
    @OptIn(ExperimentalCoroutinesApi::class)
    val today = flow {
        while (true) {
            emit(todayStart())
            delay(30_000)
        }
    }.distinctUntilChanged().flatMapLatest { app.dao.importedSince(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    fun acknowledge(text: String) { hub.notice.compareAndSet(text, null) }
    fun viewed(hash: String) { hub.showLatest.compareAndSet(hash, null) }
    fun connect() = hub.discover(true)
    fun disconnect() = hub.stop()
    fun mode(mode: Mode) = hub.changeMode(mode)
    fun confirm(mirror: Boolean, priority: Boolean, monitor: Boolean, previewCleanup: Boolean = false,
                releaseStills: Boolean = false) {
        val live = monitor && app.prefs.state.value.useViewfinder
        hub.confirm(Consent(mirror, priority, live, live && previewCleanup, releaseStills))
    }
    fun edit(block: (Options) -> Options) = app.prefs.edit(block)
    fun pause() = hub.togglePause()
    fun refresh() = hub.send(Command.Rescan)
    fun import(keys: Set<String>) = hub.send(Command.Import(keys))
    fun retry(task: TransferTask) {
        if (link.value.camera?.identity != task.remote.camera || !link.value.connected)
            hub.notice.value = app.getString(R.string.notice_connect_original_camera)
        else hub.send(Command.Retry(task.key))
    }
    fun dismiss(task: TransferTask) {
        if (task.error == null) return
        val current = link.value
        if (current.connected && current.camera?.identity == task.remote.camera)
            hub.send(Command.Dismiss(task.key, task.enqueued))
        else if (current.busy) hub.notice.value = app.getString(R.string.notice_state_changing)
        else viewModelScope.launch { app.dao.dismissFailed(task.key, task.enqueued) }
    }
    suspend fun thumb(photo: RemotePhoto) = hub.thumb(photo)
    fun rate(photo: Photo, stars: Int) {
        viewModelScope.launch { app.dao.rate(photo.sha256, stars.coerceIn(0, 5)) }
    }
    fun favorite(photo: Photo) {
        viewModelScope.launch { app.dao.favorite(photo.sha256) }
    }
    fun export(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                val stream = app.contentResolver.openOutputStream(uri, "wt") ?: error("open")
                stream.bufferedWriter().use { it.write(diagnostics.export(link.value)) }
            }.isSuccess
            hub.notice.value = app.getString(if (ok) R.string.notice_exported else R.string.notice_export_failed)
        }
    }
}
