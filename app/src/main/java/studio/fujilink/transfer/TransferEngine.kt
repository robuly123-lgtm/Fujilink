package studio.fujilink.transfer

import android.mtp.MtpEvent.*
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import studio.fujilink.R
import studio.fujilink.core.*
import studio.fujilink.data.LibraryDao
import studio.fujilink.data.TransferTask
import studio.fujilink.usb.*

/** Diffs membership, not numeric handle order. PTP handles can disappear and be reused. */
internal class ObjectIndex {
    private var started = false
    private var previous = emptySet<Int>()
    private var last: IntArray? = null
    private val fresh = hashSetOf<Int>()
    fun diff(handles: IntArray): Pair<Set<Int>, Set<Int>> {
        // Idle tether polling usually returns the identical list. Avoid boxing the
        // entire card and creating three sets twice a second in this common case.
        if (last?.contentEquals(handles) == true) return emptySet<Int>() to emptySet()
        last = handles.copyOf()
        val now = handles.toCollection(linkedSetOf())
        val added = now - previous
        val removed = previous - now
        if (started) fresh.addAll(added)
        started = true
        fresh.removeAll(removed)
        previous = now
        return added to removed
    }
    fun isNew(handle: Int) = handle in fresh
    fun observed(handle: Int) { fresh.add(handle) }
}

internal class TransferRuntime(
    val hub: LinkHub, val dao: LibraryDao, val store: PhotoStore, val settings: StateFlow<Options>,
    val trace: (String) -> Unit,
)

// A Fuji buffer shift changes the handle on files already waiting behind the head.
// Carry only the time of the first observation, never verification or permission.
internal fun pendingStillTimes(photos: Collection<RemotePhoto>, pending: Set<Int>,
                               observed: Map<Int, Long>): Map<RemotePhoto, Long> {
    if (pending.isEmpty()) return emptyMap()
    val times = mutableMapOf<RemotePhoto, Long>()
    val seen = hashSetOf<RemotePhoto>()
    for (photo in photos) {
        if (photo.storage != FUJI_STILLS || !photo.canIndex()) continue
        val key = photo.copy(handle = 0)
        if (!seen.add(key)) times.remove(key)
        else if (photo.handle in pending) observed[photo.handle]?.let { times[key] = it }
    }
    return times
}

/**
 * Single logical owner of the USB session. Camera I/O is never launched from UI, database
 * collectors or a per-photo coroutine. Android disk verification may overlap one USB read.
 */
internal class TransferEngine(
    private val runtime: TransferRuntime, private val session: SessionQueue, private val port: CameraPort,
    private val updateWakeLock: (Boolean) -> Unit, private val imported: () -> Unit
) {
    private val hub = runtime.hub
    private val dao = runtime.dao
    private val trace = runtime.trace
    private val index = ObjectIndex()
    private val catalog = LinkedHashMap<Int, RemotePhoto>()
    private val queue = LinkedHashMap<String, TransferTask>()
    private val failures = linkedMapOf<String, String>()
    private var outOfSpace = false
    private val reading = LinkedHashSet<Int>()
    private val deferred = HashMap<Int, Pair<Long, Int>>()
    private val stableAt = HashMap<Int, Long>()
    private val known = HashSet<String>()
    private val doneHere = HashSet<String>()
    private val announced = HashSet<Int>()
    private var knownChanged = true
    private var photosChanged = true
    private val tether = session.mode == Mode.TETHER
    private val viewfinder = if (tether && session.monitorRequested) port.viewfinder else null
    private val monitor = LiveMonitor(viewfinder, { feed ->
        if (!session.closed) {
            feed.issue?.let { hub.diagnostic.firstProblem(Diagnostics.Area.LIVE, it) }
            hub.live.value = feed
        }
    }, trace)
    // Choosing a phone destination must work even with an old manual-only live-view filter.
    private val verifiedTransfer = tether && (session.releaseRequested || session.recording != RecordingTarget.UNCHANGED) &&
        (session.verifiedCamera == null || session.verifiedCamera == port.info.identity)
    private val release = if (session.releaseRequested && verifiedTransfer) port.stillRelease else null
    // A late ObjectAdded, a manual import or a persisted newCapture flag is insufficient.
    // Only a real addition to this port's catalog after its baseline can qualify.
    private val protectedHandles = hashSetOf<Int>()
    private val releasable = hashSetOf<Int>()
    private val awaitingRemoval = mutableMapOf<Int, Pair<RemotePhoto, Long>>()
    private var firstStill: Int? = null
    private var releasedFiles = 0
    private var beforeShift = emptyMap<RemotePhoto, Long>()
    private var reconcileAfterRelease = false
    private var releaseIssue: String? = null
    private var releaseBlocked = false
    // Only the completed file caught by a pause, never a sent or uncertain DeleteObject.
    private var pausedRelease: Pair<TransferTask, Saved>? = null
    private fun options() = runtime.settings.value.forSession(session.photosOnly, verifiedTransfer)
    private var seenOptions = options()
    private var nextScan = 0L
    private var scanBeforePreview = false
    private var nextStatus = 0L
    private var nextHint = 0L
    private var lastFree: Int? = null
    private var total = 0
    private var lastUi = 0L
    private var dirty = false
    private var scanFailures = 0
    private var initialScan = true
    private var fullRescan = false
    private var nextReuseCheck = 0L
    private var reuseIndex = 0
    private var lastProblem = ""
    private var lastCameraState = ""
    private fun now() = SystemClock.elapsedRealtime()

    private suspend fun checkRunning() {
        currentCoroutineContext().ensureActive()
        if (session.closed) throw CancellationException(tr(R.string.session_ended))
    }

    suspend fun run() {
        val id = port.info.identity
        if (verifiedTransfer) session.verifiedCamera = id
        if (session.pendingCamera != id) {
            session.pendingCaptures.clear()
            session.pendingCamera = id
        }
        known.addAll(dao.knownKeys(id))
        hub.known.value = emptySet()
        hub.remote.value = emptyList()
        dao.tasksFor(id).forEach { task ->
            queue[task.key] = task
            task.error?.let { failures[task.key] = it }
        }
        checkRunning()
        trace(tr(R.string.trace_queue_loaded, queue.size))
        if (tether) {
            trace(tr(if (session.monitorRequested) R.string.mode_live else R.string.mode_instant))
            trace(tr(if (release != null) R.string.trace_still_enabled else R.string.trace_still_disabled))
            if (session.releaseRequested && release == null) {
                releaseIssue = tr(R.string.still_not_available)
                trace(checkNotNull(releaseIssue))
            }
        }
        hub.live.value = if (session.failedLiveAttempt == hub.previewAttempt.value)
            LiveFeed(issue = tr(R.string.live_interrupted_resumed)) else LiveFeed()
        val unavailable = when {
            !session.monitorRequested || viewfinder != null -> null
            !port.info.isFuji || !port.info.model.trim().equals("X-T5", true) || port.info.usbMode != 5 ->
                tr(R.string.live_tether_unconfirmed)
            port.info.stores.none { it.live } -> tr(R.string.live_no_store)
            else -> tr(R.string.live_no_interface)
        }
        unavailable?.let(trace)
        hub.state.update { if (session.closed) it else LinkState(Phase.SCANNING, session.deviceName, cameraState(port.info),
            tr(R.string.engine_reading_camera), sessionMode = session.mode, liveSupported = viewfinder != null,
            reason = unavailable, monitorSession = session.monitorSession, photosOnly = session.photosOnly,
            verifiedTransfer = verifiedTransfer) }
        updateIssue()
        nextStatus = now() + 12_000
        while (true) {
            checkRunning()
            if (tether || initialScan || reading.isNotEmpty() || deferred.isNotEmpty()) updateWakeLock(true)
            processCommands()
            checkRunning()
            if (outOfSpace && !hub.paused.value) {
                outOfSpace = false
                updateIssue()
            }
            val opts = options()
            if (opts.auto != seenOptions.auto || opts.filter != seenOptions.filter || opts.rule != seenOptions.rule) {
                seenOptions = opts
                catalog.values.chunked(128).forEach { enqueue(it, false) }
            }
            if (now() >= nextScan) scan()
            if (now() >= nextStatus) status()
            if (reconcileAfterRelease && scanFailures > 0) { delay(55); continue }
            deferred.forEach { (id, value) -> if (value.first <= now()) reading.add(id) }
            if (reading.isNotEmpty()) readBatch()
            if (initialScan && reading.isEmpty() && scanFailures == 0) {
                initialScan = false
                trace(tr(R.string.trace_baseline, catalog.size))
                reconcileQueue()
                dirty = true
            }
            if (reconcileAfterRelease) {
                if (reading.isNotEmpty()) continue
                reconcileAfterRelease = false
                beforeShift = emptyMap()
                reconcileQueue()
            }
            if (dirty && (reading.isEmpty() || now() - lastUi >= 300)) publishCatalog()
            if (!dirty) publishGallery()
            // Some bodies acknowledge the command before updating the catalog. Wait for
            // disappearance or a different object before touching the next handle or Live.
            if (!releaseBlocked && awaitingRemoval.isNotEmpty()) {
                if (awaitingRemoval.values.any { now() - it.second >= 2_000 }) {
                    blockRelease(tr(R.string.still_still_present))
                } else {
                    if (scanFailures == 0) {
                        reconcileAfterRelease = true
                        fullRescan = true
                        nextScan = 0
                    }
                    delay(150)
                    continue
                }
            }
            val held = pausedRelease
            if (held != null) {
                if (hub.paused.value && !releaseBlocked) {
                    pollEvent(50)
                    delay(60)
                    continue
                }
                pausedRelease = null
                if (!releaseBlocked) releaseVerified(held.first, held.second, resuming = true)
                continue
            }
            val currentOptions = options()
            fun eligible(task: TransferTask) =
                task.error == null && task.remote.sameObject(catalog[task.remote.handle]) &&
                    (task.manual || currentOptions.accepts(task.remote, task.newCapture))
            // Room insertion order may differ from the device queue after a burst or renumbering.
            val head = firstStill.takeIf { !releaseBlocked }
            val candidate = when {
                hub.paused.value || head in deferred -> null
                else -> head?.let { catalog[it]?.key() }?.let(queue::get)?.takeIf(::eligible)
                    ?: queue.values.firstOrNull(::eligible)
            }
            if (candidate != null) {
                updateWakeLock(true)
                if (viewfinder != null) {
                    hub.progress.value = Progress(candidate.key, candidate.remote.name,
                        TransferStage.PREPARING, total = candidate.remote.bytes)
                }
                if (tether) handlePreview(false, candidate.remote.takeIf { candidate.newCapture })
                // Let a second capture (especially the other half of RAW+JPEG)
                // start its own stability interval while this file settles. No
                // transfer, preview or thumbnail runs during the event wait.
                val settle = settleTime(candidate.remote)
                if (tether && settle > 0) {
                    pollEvent(minOf(40L, settle))
                    if (reading.isEmpty() && now() < nextScan) {
                        checkHint()
                        if (now() < nextScan) delay(minOf(12L, settleTime(candidate.remote)))
                    }
                    continue
                }
                val saved = transfer(candidate, currentOptions)
                checkRunning()
                if (tether) {
                    if (saved != null) {
                        releaseVerified(candidate, saved)
                        checkRunning()
                        if (viewfinder != null && candidate.newCapture) monitor.afterCapture()
                    }
                    pollEvent(2)
                    scanBeforePreview = viewfinder != null
                } else serveThumb()
                continue
            }
            if (hub.progress.value?.stage == TransferStage.PREPARING) hub.progress.value = null
            if (tether && !hub.monitoring.value) handlePreview(false)
            if (serveThumb()) continue
            if (reading.isNotEmpty()) continue
            if (!tether && deferred.isEmpty()) updateWakeLock(false)
            if (tether) {
                val canWatch = !initialScan && hub.monitoring.value && viewfinder != null &&
                    (release == null || deferred.keys.none { it in releasable })
                // A second still can arrive without an interrupt during either read.
                // Check once after the queue drains, before restarting OpenCapture.
                if (canWatch && scanBeforePreview && scanFailures == 0) {
                    nextScan = 0
                    continue
                }
                pollEvent(if (canWatch) 2 else 60)
                checkHint()
                if (reading.isNotEmpty() || now() >= nextScan) continue
                checkRunning()
                val watching = handlePreview(canWatch && hub.monitoring.value)
                if (watching) { delay(14); continue }
            }
            delay(if (tether) 65 else 150)
        }
    }

    private fun settleTime(p: RemotePhoto): Long {
        // The head of a confirmed RAM queue has two further size-checked USB reads
        // and a final ObjectInfo check. Don't stall the shutter for a card-write delay.
        val wait = if (release != null && !releaseBlocked && firstStill == p.handle &&
            p.storage == FUJI_STILLS && p.handle in releasable && p.isReady()) 100L else 260L
        return (wait - (now() - (stableAt[p.handle] ?: 0L))).coerceAtLeast(0)
    }

    private fun checkHint() {
        if (now() >= nextHint && now() < nextScan && !session.closed) {
            nextHint = now() + 225
            if (session.checkBufferChange(port::bufferChanged)) {
                nextScan = 0
                nextReuseCheck = 0
            }
        }
    }

    private fun handlePreview(visible: Boolean, capture: RemotePhoto? = null): Boolean {
        val attempt = hub.previewAttempt.value
        if (session.failedLiveAttempt == attempt) return false
        return try {
            if (capture == null) monitor.tick(now(), visible, attempt)
            else {
                monitor.suspendPreview(capture)
                false
            }
        }
        catch (e: TransportLost) {
            session.failedLiveAttempt = attempt
            throw e
        }
    }

    // Some bodies reassign every handle after a power cycle. Only a *unique* match
    // with storage, original name, size, date, format and dimensions can resume.
    private suspend fun reconcileQueue() {
        val missing = queue.values.filter { task ->
            task.error == null && task.remote.handle !in deferred &&
                !task.remote.sameObject(catalog[task.remote.handle])
        }
        if (missing.isEmpty()) return
        val groups = catalog.values.groupBy { it.reconnectKey() }
        for (task in missing) {
            checkRunning()
            val match = task.remote.reconnectKey()?.let { groups[it]?.singleOrNull() }
            if (match == null) {
                fail(task, tr(R.string.fail_object_missing))
                continue
            }
            val key = match.key()
            val pending = queue[key]
            val next = task.copy(key = key, remote = match, manual = task.manual || pending?.manual == true,
                newCapture = task.newCapture || pending?.newCapture == true)
            queue.remove(task.key)
            if (key in doneHere || (key in known && dao.bySource(key)?.let(runtime.store::exists) == true)) {
                dao.removeTask(task.key)
            } else {
                dao.rebind(task.key, next)
                queue[key] = next
            }
            trace(tr(R.string.trace_queue_rebound))
        }
    }

    private suspend fun processCommands() {
        while (true) {
            when (val command = session.commands.tryReceive().getOrNull() ?: return) {
                is Command.Import -> enqueue(catalog.values.filter { it.key() in command.keys }, true)
                is Command.Retry -> {
                    val old = queue[command.key] ?: continue
                    if (!old.remote.sameObject(catalog[old.remote.handle])) {
                        hub.notice.value = tr(R.string.notice_object_not_found)
                        continue
                    }
                    val task = old.copy(error = null, manual = true, tries = 0)
                    dao.update(task)
                    queue[task.key] = task
                    hub.paused.value = false
                }
                Command.Rescan -> {
                    nextScan = 0
                    nextStatus = 0
                    fullRescan = true
                    deferred.clear()
                    lastProblem = ""
                    updateIssue()
                }
                is Command.Dismiss -> {
                    // User explicitly discarded a permanently failed task (for example a
                    // volatile tether object that vanished after a reconnect).
                    val old = queue[command.key] ?: continue
                    if (old.error == null || old.enqueued != command.enqueued ||
                        dao.dismissFailed(old.key, old.enqueued) != 1) continue
                    queue.remove(old.key)
                    failures.remove(old.key)
                    updateIssue()
                    trace(tr(R.string.trace_task_dismissed))
                }
            }
        }
    }

    private suspend fun scan() {
        nextScan = now() + if (tether) 550 else 12_000
        val handles = try { port.handles() }
        catch (e: PtpRefused) {
            if (++scanFailures >= 5) throw TransportLost(e.detail, e)
            nextScan = now() + 550
            return
        }
        scanFailures = 0
        scanBeforePreview = false
        checkRunning()
        if (release != null && !releaseBlocked && port.stillRelease == null)
            blockRelease(tr(R.string.still_identity_unknown))
        total = handles.size
        val (added, removed) = index.diff(handles)
        if (release != null) {
            firstStill = handles.firstOrNull()
            if (initialScan) protectedHandles.addAll(handles.asList())
            else {
                // A baseline object that moved could now look new. Keep collecting, revoke releases.
                if (!releaseBlocked && removed.any { it in protectedHandles }) blockRelease(tr(R.string.still_identity_unknown))
                for (handle in added) if (handle !in protectedHandles) releasable.add(handle)
            }
        }
        if (tether) {
            if (initialScan && session.pendingCaptures.isNotEmpty()) session.pendingCaptures.retainAll(handles.toSet())
            for (handle in added) if (index.isNew(handle)) session.pendingCaptures.add(handle)
        }
        if (added.isNotEmpty() || removed.isNotEmpty() || initialScan) {
            trace("GetObjectHandles · +${added.size} / −${removed.size}")
            dirty = true
        }
        for (handle in removed) {
            if (handle == pausedRelease?.first?.remote?.handle && !releaseBlocked)
                blockRelease(tr(R.string.still_changed))
            releasable.remove(handle)
            if (awaitingRemoval.remove(handle) != null) {
                releasedFiles++
                trace(tr(R.string.trace_still_gone))
            }
            session.pendingCaptures.remove(handle)
            // A later shot can use the same volatile handle, size, name and time.
            // Do not trust the old key after a disappearance; compare actual bytes.
            catalog.remove(handle)?.let {
                if (tether) {
                    val oldKey = it.key()
                    doneHere.remove(oldKey)
                    if (known.remove(oldKey)) knownChanged = true
                }
                photosChanged = true
            }
            announced.remove(handle)
            reading.remove(handle)
            deferred.remove(handle)
            stableAt.remove(handle)
        }
        updateCamera(port.info)
        if (removed.isNotEmpty() && !initialScan && !reconcileAfterRelease) {
            queue.values.filter { it.error == null && it.remote.handle in removed }.forEach {
                fail(it, tr(R.string.fail_object_removed))
            }
        }
        if (fullRescan) {
            reading.addAll(handles.asList())
            fullRescan = false
        } else reading.addAll(added)
        if (tether && port.info.looksTethered() && handles.isNotEmpty() && now() >= nextReuseCheck) {
            // Fuji can reuse a volatile handle between two polls without announcing it.
            // Bound the cost even if the camera also presents a full physical card.
            val volatileStores = port.info.stores.filter { it.volatile }.map { it.id }
            repeat(minOf(8, handles.size)) {
                val handle = handles[reuseIndex % handles.size]
                reuseIndex = (reuseIndex + 1) % handles.size
                if (catalog[handle]?.storage in volatileStores) reading.add(handle)
            }
            nextReuseCheck = now() + 2000
        }
    }

    private fun cameraState(info: CameraInfo) = info.copy(
        releaseStills = release != null && !releaseBlocked, releasedFiles = releasedFiles)

    private fun updateCamera(info: CameraInfo) {
        if (session.closed) return
        val state = tr(R.string.engine_camera_state, info.usbMode?.toString() ?: "?", info.mediaRecord?.toString() ?: "?",
            info.priority?.toString() ?: "?", info.bufferFree?.toString() ?: "?",
            info.stores.joinToString("/") { it.id.toString(16) })
        if (state != lastCameraState) {
            lastCameraState = state
            trace(tr(R.string.trace_camera_state, state))
        }
        val camera = cameraState(info)
        if (hub.state.value.camera != camera) hub.state.update { it.copy(camera = camera) }
        val slots = info.bufferFree
        fun lowBuffer(count: Int) = if (count == 0) tr(R.string.notice_buffer_full_engine)
            else tr(R.string.notice_buffer_low_engine, count)
        if (slots != null && slots != lastFree) {
            if (slots <= 2) hub.notice.value = lowBuffer(slots)
            else lastFree?.takeIf { it <= 2 }?.let { hub.notice.compareAndSet(lowBuffer(it), null) }
        }
        if (slots != null && slots > 2 && lastProblem == tr(R.string.problem_storage_full)) {
            hub.notice.compareAndSet(lastProblem, null)
            lastProblem = ""
            updateIssue()
            dirty = true
        }
        lastFree = slots
    }

    private fun status() {
        nextStatus = now() + if (tether) 8_000L else 30_000L
        try {
            val previous = port.info.stores.map { it.id }.toSet()
            val info = port.refresh()
            validateMode(info, session.mode)
            // Preserve any outstanding originals even if recording settings drift mid-session.
            if (tether && !session.recording.accepts(info.mediaRecord) && !releaseBlocked)
                blockRelease(session.recording.mismatch(info.mediaRecord))
            if (release != null && !releaseBlocked && (previous != info.stores.map { it.id }.toSet() ||
                    info.readableStores().singleOrNull()?.confirmedStillRam != true || info.usbMode != 5))
                blockRelease(tr(R.string.still_identity_unknown))
            updateCamera(info)
        } catch (e: PtpRefused) { trace(e.detail) }
    }

    private suspend fun readBatch() {
        val batch = ArrayList<RemotePhoto>()
        val chunk = reading.take(if (tether) 24 else 64)
        for (handle in chunk) {
            checkRunning()
            reading.remove(handle)
            if (tether && port.info.isFuji && handle == FUJI_LIVE_HANDLE) continue
            val obj = try { port.inspect(handle) } catch (e: PtpRefused) {
                if (e.response !in setOf(0x2008, 0x2009, 0x200f, 0x2019, 0xa001, 0xa002)) throw e
                null
            }
            if (obj == null || (obj.kind() != null && !obj.isReady())) {
                val count = (deferred[handle]?.second ?: 0) + 1
                if (count <= 10) deferred[handle] = (now() + minOf(count * 220L, 2000L)) to count
                else {
                    deferred.remove(handle)
                    session.pendingCaptures.remove(handle)
                    lastProblem = tr(R.string.problem_objects_unreadable)
                    updateIssue()
                    trace(tr(R.string.trace_object_unavailable))
                    if (index.isNew(handle)) hub.notice.value = lastProblem
                    queue.values.filter { it.remote.handle == handle && it.error == null }.forEach {
                        fail(it, lastProblem)
                    }
                }
                continue
            }
            deferred.remove(handle)
            if (!obj.isReady() || isLive(tether && port.info.isFuji, obj.storage, obj.handle)) continue
            // An interrupt can arrive before GetObjectInfo completes. A reopened engine's
            // first scan is still a baseline, except for already observed volatile shots.
            if (tether && handle in session.pendingCaptures &&
                port.info.stores.any { it.volatile && it.id == obj.storage }) index.observed(handle)
            val old = catalog.put(handle, obj)
            val addedEvent = announced.remove(handle)
            val acknowledged = awaitingRemoval[handle]
            if (acknowledged != null) {
                if (obj.sameObject(acknowledged.first)) continue
                // The other member of a pair may have taken over the released handle.
                awaitingRemoval.remove(handle)
                releasedFiles++
                trace(tr(R.string.trace_still_reused))
                updateCamera(port.info)
                releasable.add(handle)
            }
            if (obj.sameObject(old)) {
                if (old?.thumbBytes != obj.thumbBytes) photosChanged = true
                if (addedEvent && tether && port.info.stores.any { it.id == obj.storage && it.volatile }) {
                    val key = obj.key()
                    doneHere.remove(key)
                    if (known.remove(key)) knownChanged = true
                    stableAt[handle] = now()
                    batch.add(obj)
                }
                continue
            }
            photosChanged = true
            if (old != null) {
                if (handle in protectedHandles && !releaseBlocked) blockRelease(tr(R.string.still_identity_unknown))
                index.observed(handle)
                if (tether) session.pendingCaptures.add(handle)
                val pending = queue[old.key()]
                if (pending != null && pending.error == null) {
                    if (obj.isGrowingFrom(old)) {
                        val replacement = pending.copy(remote = obj, key = obj.key())
                        dao.rebind(pending.key, replacement)
                        queue.remove(pending.key)
                        queue[replacement.key] = replacement
                    } else if (!reconcileAfterRelease) fail(pending, tr(R.string.fail_handle_reused))
                }
            }
            stableAt[handle] = if (beforeShift.isEmpty()) now() else beforeShift[obj.copy(handle = 0)] ?: now()
            batch.add(obj)
        }
        if (batch.isNotEmpty()) enqueue(batch, false)
        for (handle in chunk) if (handle !in deferred) session.pendingCaptures.remove(handle)
        dirty = true
    }

    private suspend fun enqueue(items: List<RemotePhoto>, manual: Boolean) {
        val opts = options()
        val batch = ArrayList<TransferTask>()
        for (obj in items) {
            checkRunning()
            val isNew = index.isNew(obj.handle)
            if (!manual && !opts.accepts(obj, isNew)) continue
            val key = obj.key()
            if (key in doneHere && !manual) continue
            val waiting = queue[key]
            if (waiting != null) {
                if (manual && (!waiting.manual || waiting.error != null)) {
                    val task = waiting.copy(manual = true, error = null, tries = 0)
                    dao.update(task)
                    queue[key] = task
                }
                continue
            }
            if (!manual && !isNew && !tether && key in known && obj.canIndex()) {
                val saved = dao.bySource(key)
                if (saved != null && runtime.store.exists(saved)) continue
                if (known.remove(key)) knownChanged = true
            }
            val task = TransferTask(key, obj, System.currentTimeMillis(), manual, newCapture = isNew)
            queue[key] = task
            batch.add(task)
        }
        if (batch.isNotEmpty()) {
            dao.enqueue(batch)
            trace(tr(R.string.trace_enqueued, batch.size))
        }
    }

    // Only the camera gallery consumes these snapshots. The monitor does not
    // need an O(card size) copy after every file in a long burst.
    private fun publishGallery() {
        if (session.closed) return
        if (photosChanged && hub.remote.subscriptionCount.value > 0) {
            hub.remote.value = catalog.values.toList().asReversed()
            photosChanged = false
        }
        if (knownChanged && hub.known.subscriptionCount.value > 0) {
            hub.known.value = known.toSet()
            knownChanged = false
        }
    }

    private fun publishCatalog() {
        if (session.closed) return
        dirty = false
        lastUi = now()
        val message = when {
            lastProblem.isNotEmpty() -> lastProblem
            initialScan -> tr(R.string.engine_reading_camera)
            tether -> tr(R.string.engine_wait_shutter)
            else -> tr(R.string.engine_reader_connected)
        }
        hub.state.update { if (session.closed) it else it.copy(
            phase = if (initialScan) Phase.SCANNING else Phase.READY,
            scanned = (total - reading.size).coerceAtLeast(0), total = total, message = message,
        ) }
    }

    private suspend fun pollEvent(timeout: Long): CameraEvent? {
        val event = port.event(timeout) ?: return null
        if (port.info.isFuji && event.handle == FUJI_LIVE_HANDLE && event.code in setOf(
                EVENT_OBJECT_ADDED, EVENT_OBJECT_REMOVED, EVENT_OBJECT_INFO_CHANGED, EVENT_REQUEST_OBJECT_TRANSFER)) return event
        trace(tr(R.string.trace_ptp_event, event.code.hex()))
        when (event.code) {
            EVENT_OBJECT_ADDED, EVENT_OBJECT_INFO_CHANGED, EVENT_REQUEST_OBJECT_TRANSFER -> {
                val key = event.handle
                if (key != null && key != 0 && key != -1 && !(port.info.isFuji && key == FUJI_LIVE_HANDLE)) {
                    if (event.code != EVENT_OBJECT_INFO_CHANGED) {
                        index.observed(key)
                        if (tether) session.pendingCaptures.add(key)
                        if (event.code == EVENT_OBJECT_ADDED && key in catalog) announced.add(key)
                    }
                    // In a releasing session a delayed event may refer to an already removed file.
                    // Scan the Still list first; never authorize from the interrupt alone.
                    if (release == null || key in catalog) reading.add(key)
                }
                nextScan = 0
            }
            EVENT_OBJECT_REMOVED -> {
                if (pausedRelease != null && event.handle == pausedRelease?.first?.remote?.handle && !releaseBlocked)
                    blockRelease(tr(R.string.still_changed))
                nextScan = 0
            }
            EVENT_CAPTURE_COMPLETE, EVENT_UNREPORTED_STATUS -> {
                nextScan = 0
                nextReuseCheck = 0
            }
            EVENT_DEVICE_RESET, EVENT_STORE_ADDED, EVENT_STORE_REMOVED -> {
                // Device reset or a storage topology change invalidates the original baseline.
                if (release != null && !releaseBlocked) blockRelease(tr(R.string.still_identity_unknown))
                nextScan = 0
                nextStatus = 0
            }
            Fuji.OBJECT_ADDED -> if (port.info.isFuji) {
                nextScan = 0
                nextReuseCheck = 0
            }
            EVENT_STORAGE_INFO_CHANGED -> { nextScan = 0; nextStatus = 0 }
            EVENT_DEVICE_PROP_CHANGED -> if (event.handle == Fuji.MEDIA) nextStatus = 0
            EVENT_STORE_FULL -> {
                lastProblem = tr(R.string.problem_storage_full)
                updateIssue()
                hub.notice.value = lastProblem
            }
        }
        return event
    }

    private fun serveThumb(): Boolean {
        val request = session.thumbs.tryReceive().getOrNull() ?: return false
        if (!request.answer.isActive) return true
        val p = request.photo
        if (!p.sameObject(catalog[p.handle])) {
            request.answer.complete(null)
            return true
        }
        try { request.answer.complete(port.thumb(p)) }
        catch (e: Exception) {
            request.answer.complete(null)
            if (e is TransportLost) throw e
        }
        return true
    }

    private fun updateIssue() {
        if (session.closed) return
        val issue = when {
            outOfSpace -> NoSpace().detail
            failures.isNotEmpty() -> tr(R.string.issue_failed_count, failures.size, failures.values.first())
            else -> releaseIssue ?: lastProblem.ifEmpty { null }
        }
        hub.state.update { it.copy(transferIssue = issue) }
    }

    private suspend fun fail(task: TransferTask, reason: String, attempt: Int = task.tries) {
        val failed = task.copy(error = reason, tries = attempt)
        queue[task.key] = failed
        dao.update(failed)
        failures[task.key] = reason
        updateIssue()
        hub.notice.value = reason
        trace(tr(R.string.trace_task_failed, reason))
    }

    private fun blockRelease(reason: String) {
        if (releaseBlocked) return
        releaseBlocked = true
        releaseIssue = reason
        trace(reason)
        hub.diagnostic.firstProblem(Diagnostics.Area.STILL, reason)
        updateCamera(port.info)
        updateIssue()
    }

    // Outside the download retry loop: a lost acknowledgement must never repeat a deletion
    // or turn a published original back into a pending transfer.
    private suspend fun releaseVerified(task: TransferTask, saved: Saved, resuming: Boolean = false) {
        val operation = release ?: return
        val p = task.remote
        if (releaseBlocked || !task.newCapture || p.storage != FUJI_STILLS || !releasable.remove(p.handle)) return
        val context = currentCoroutineContext()
        var paused = false
        fun active(): Boolean {
            if (hub.paused.value) paused = true
            return !paused && context.isActive && !session.closed && !releaseBlocked && catalog[p.handle] == p
        }
        fun deferIfPaused(): Boolean {
            if (!paused || session.closed || releaseBlocked || !context.isActive || catalog[p.handle] != p) return false
            pausedRelease = task to saved
            releasable.add(p.handle)
            return true
        }
        try {
            if (resuming) {
                // The phone file or the bytes behind a reused number could have changed
                // while paused. Recheck both, even if the metadata is indistinguishable.
                if (catalog[p.handle] != p || port.inspect(p.handle) != p) throw LinkError(tr(R.string.still_changed))
                val check = VerifiedStream(p.bytes)
                port.reread(p, check::accept)
                if (check.complete() != Digest(p.bytes, saved.photo.sha256)) throw LinkError(tr(R.string.still_changed))
            }
            if (!active() || !runtime.store.verifiedPublished(saved, p)) {
                if (deferIfPaused()) return
                if (!session.closed) {
                    releaseIssue = tr(R.string.still_retained)
                    trace(checkNotNull(releaseIssue))
                    updateIssue()
                }
                return
            }
            // A reset or card change can arrive on the interrupt endpoint while Bulk IN
            // is reading the original. Process pending events before the final checks.
            for (i in 1..32) {
                if (!active()) break
                val e = pollEvent(2) ?: break
                if (releaseBlocked) return
                if (i == 32 || (e.code == EVENT_OBJECT_REMOVED && e.handle == p.handle)) {
                    blockRelease(tr(R.string.still_identity_unknown))
                    return
                }
            }
            if (!active() || !operation.release(p, ::active)) {
                if (deferIfPaused()) return
                if (!session.closed) {
                    trace("Still RAM · ObjectFormat ${p.format.hex()}")
                    blockRelease(tr(R.string.still_identity_unknown))
                }
                return
            }
            awaitingRemoval[p.handle] = p to now()
            trace(tr(R.string.trace_still_accepted))
            // A release can shift other handles, even when the number of objects stays constant.
            beforeShift = pendingStillTimes(catalog.values, releasable, stableAt)
            reconcileAfterRelease = true
            fullRescan = true
            nextScan = 0
        } catch (e: TransportLost) {
            trace(tr(R.string.still_unconfirmed))
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (session.recording != RecordingTarget.UNCHANGED) nextStatus = 0
            blockRelease(tr(R.string.still_release_failed, e.publicReason()))
        }
    }

    private suspend fun transfer(task: TransferTask, opts: Options): Saved? {
        val p = task.remote
        try {
            for (tryNo in 1..3) {
                checkRunning()
                val base = Progress(task.key, p.name, TransferStage.PREPARING, total = p.bytes, attempt = tryNo)
                hub.progress.value = base
                try {
                    val wait = settleTime(p)
                    if (wait > 0) delay(wait)
                    checkRunning()
                    val check = port.inspect(p.handle)
                    if (!p.sameObject(check)) {
                        if (check != null && check.isGrowingFrom(p)) {
                            // The early ObjectAdded reported a growing file. Replace the estimate,
                            // then require another stable observation before downloading.
                            val next = task.copy(key = check.key(), remote = check)
                            dao.rebind(task.key, next)
                            queue.remove(task.key)
                            queue[next.key] = next
                            failures.remove(task.key)?.let { failures[next.key] = it }
                            catalog[p.handle] = check
                            photosChanged = true
                            stableAt[p.handle] = now()
                            dirty = true
                            return null
                        }
                        throw IntegrityError(tr(R.string.error_object_unstable))
                    }
                    checkRunning()
                    val result = runtime.store.save(port, task, opts, tryNo) { hub.progress.value = it }
                    queue.remove(task.key)
                    if (failures.remove(task.key) != null) updateIssue()
                    doneHere.add(task.key)
                    if (known.add(task.key)) knownChanged = true
                    if (result.fresh) {
                        if (!session.closed) {
                            hub.received.value = ReceivedPhoto(result.photo, now())
                            if (opts.autoPreview && viewfinder == null && !session.photosOnly)
                                hub.showLatest.value = result.photo.sha256
                        }
                        if (opts.vibrate) imported()
                    }
                    return result
                } catch (e: Exception) {
                    if (session.closed || e is CancellationException || e is TransportLost || e is SecurityException) throw e
                    if (e is NoSpace) {
                        hub.paused.value = true
                        outOfSpace = true
                        updateIssue()
                        hub.notice.value = e.detail
                        trace(e.detail)
                        return null
                    }
                    if (tryNo >= 3) {
                        fail(task, e.publicReason(), tryNo)
                        return null
                    }
                    trace(tr(R.string.trace_auto_retry, e.publicReason(), tryNo))
                    hub.progress.value = base.copy(stage = TransferStage.RETRY)
                    delay(450L * tryNo)
                }
            }
        } finally { hub.progress.value = null }
        return null
    }
}
