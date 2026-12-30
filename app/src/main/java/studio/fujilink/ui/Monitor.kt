package studio.fujilink.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import studio.fujilink.MainViewModel
import studio.fujilink.R
import studio.fujilink.core.*
import studio.fujilink.data.Photo
import studio.fujilink.data.localizedSourceCheck
import studio.fujilink.preview.PhotoDecoder
import studio.fujilink.usb.LiveFeed

internal fun decodeViewfinder(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..4096 ||
        bounds.outHeight !in 1..4096 || bounds.outWidth * bounds.outHeight > 4_194_304) return null
    return try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } catch (_: OutOfMemoryError) { null }
}

private data class DisplayFrame(val at: Long = 0, val bitmap: Bitmap? = null)

private data class Review(val photo: Photo, val image: Preview)

// Keep the last rendered capture, its filename and its EXIF together while the
// next one decodes. A new session never inherits a previous capture or zoom.
@Composable private fun review(photo: Photo, session: Long?): Review = key(session) {
    val resolver = LocalContext.current.contentResolver
    val shown by produceState(Review(photo, Preview(null, true)), photo.sha256, photo.uri) {
        value = Review(photo, Preview(PhotoDecoder.frame(resolver, photo), false))
    }
    shown
}

// StateFlow keeps just the latest USB frame while one decode is in progress. A slow
// phone can finish that decode without queueing every subsequent frame.
@Composable private fun livePicture(vm: MainViewModel, feed: LiveFeed): DisplayFrame {
    if (feed.jpeg == null) return DisplayFrame()
    val stream = remember(vm) {
        vm.live.map { DisplayFrame(it.at, it.jpeg?.let(::decodeViewfinder)) }
            .flowOn(Dispatchers.Default).buffer(0)
    }
    val frame by stream.collectAsStateWithLifecycle(DisplayFrame(), minActiveState = Lifecycle.State.RESUMED)
    val at = frame.at
    var expired by remember(at) { mutableStateOf(SystemClock.elapsedRealtime() >= at + 2500) }
    LaunchedEffect(at) {
        if (!expired) {
            delay((at + 2500 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            expired = true
        }
    }
    return if (expired) DisplayFrame(at) else frame
}

@Composable internal fun MonitorScreen(
    vm: MainViewModel, link: LinkState, opts: Options, disconnect: () -> Unit,
    preview: (String) -> Unit, gallery: () -> Unit, tasks: () -> Unit, menu: @Composable () -> Unit,
) {
    ImmersiveBars()
    val view = LocalView.current
    LifecycleResumeEffect(vm, link.connected) {
        val old = view.keepScreenOn
        if (link.connected) view.keepScreenOn = true
        vm.monitoring(true)
        onPauseOrDispose {
            vm.monitoring(false)
            view.keepScreenOn = old
        }
    }
    if (link.photosOnly && link.phase == Phase.READY) {
        val latest by vm.received.collectAsStateWithLifecycle()
        val photo = latest?.photo
        if (photo != null) {
            val progress by vm.progress.collectAsStateWithLifecycle()
            val paused by vm.paused.collectAsStateWithLifecycle()
            // Replace the canvas, gesture handlers and metadata as a single unit.
            val shown = review(photo, link.monitorSession)
            key(shown.photo.sha256) {
                InstantPhoto(vm, shown.photo, shown.image, link, progress, paused, disconnect, preview, tasks, menu)
            }
            return
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
        MonitorContent(vm, link, opts, disconnect, preview, gallery, tasks, menu)
    }
}

// Collect the changing frame, review and progress inside the same composition that
// renders them. The constraints can stay unchanged across thousands of USB updates.
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun BoxWithConstraintsScope.MonitorContent(
    vm: MainViewModel, link: LinkState, opts: Options, disconnect: () -> Unit,
    preview: (String) -> Unit, gallery: () -> Unit, tasks: () -> Unit, menu: @Composable () -> Unit,
) {
    val feed by vm.live.collectAsStateWithLifecycle()
    val latest by vm.received.collectAsStateWithLifecycle()
    val progress by vm.progress.collectAsStateWithLifecycle()
    val paused by vm.paused.collectAsStateWithLifecycle()
    val tether = link.sessionMode == Mode.TETHER
    val ready = link.phase == Phase.READY
    val viewfinder = tether && link.liveSupported
    val input = feed.takeIf { ready && tether && progress == null }
    val shot = latest?.takeIf { !link.photosOnly && opts.autoPreview && ready }
    var recent by remember(shot) {
        mutableStateOf(shot != null && SystemClock.elapsedRealtime() < shot.at + 2500)
    }
    LaunchedEffect(shot) {
        if (shot != null && recent) {
            delay((shot.at + 2500 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            recent = false
        }
    }
    // Keep decoding live frames independently of the latest verified local file.
    val picture = if (viewfinder && input != null) livePicture(vm, input) else null
    val live = picture?.bitmap
    val showLive = live != null
    // Keep one local review ready across live/transfer transitions. A new
    // decoded live frame always wins, even while the review is loading.
    val saved = shot?.photo?.let { review(it, link.monitorSession) }
    val shown = saved?.takeUnless { showLive || (viewfinder && progress != null && it.photo.sourceIncomplete()) }
    val photo = shown?.photo
    val frame = shown?.image?.frame
    val thumbnail = shot?.photo?.takeIf { showLive }
    val issue = when {
        input == null -> null
        input.issue != null -> input.issue
        link.reason != null -> link.reason
        picture != null && picture.at > 0 && live == null ->
            stringResource(if (SystemClock.elapsedRealtime() >= picture.at + 2500) R.string.live_not_refreshed else R.string.live_decode_failed)
        else -> null
    }
    val retry = if (link.liveSupported && feed.retryable && feed.issue != null) vm::retryPreview else null
    val camera = link.camera
    var controls by remember(link.usbName, link.connected) { mutableStateOf(false) }
    val clean = showLive && !controls
    val manual = !opts.auto || opts.rule == Selection.MANUAL
    // Android 10 may clip accessibility targets behind hidden system bars.
    // Only the controls need this margin; live pixels can use the full area.
    val endInset = WindowInsets.navigationBarsIgnoringVisibility
        .exclude(WindowInsets.safeDrawing).asPaddingValues(LocalDensity.current).calculateEndPadding(
            androidx.compose.ui.platform.LocalLayoutDirection.current)
    if (!link.connected) {
        Box(Modifier.fillMaxSize().padding(horizontal = 44.dp), contentAlignment = Alignment.Center) {
            MonitorStatus(link, null, progress, paused, opts, vm::connect,
                if (tether) disconnect else vm::disconnect, null, gallery, vm::mode)
        }
        Box(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 10.dp + endInset)) { menu() }
        if (!link.busy && link.phase != Phase.CONFIRM) {
            TextButton(vm::offerModes, Modifier.align(Alignment.TopStart).padding(start = 10.dp, top = 4.dp)) {
                Text(stringResource(when {
                    opts.mode == Mode.READER -> R.string.mode_reader
                    opts.useViewfinder -> R.string.mode_live
                    else -> R.string.mode_instant
                }))
                Icon(Icons.Outlined.ExpandMore, stringResource(R.string.choose_capture_mode))
            }
        }
        return
    }
    val split = maxWidth > maxHeight && maxWidth >= 500.dp
    val barWidth = (maxWidth * .21f).coerceIn(154.dp, 188.dp)
    val panelHeight = maxHeight * .4f
    val inset = when {
        clean -> Modifier
        split -> Modifier.padding(end = barWidth + endInset)
        else -> Modifier.padding(top = 56.dp, bottom = panelHeight)
    }
    Box(Modifier.fillMaxSize().then(inset), contentAlignment = Alignment.Center) {
        when {
            photo != null -> {
                val reviewDescription = stringResource(R.string.live_review_description, photo.original)
                Box(Modifier.fillMaxSize().clickable { preview(photo.sha256) }
                    .semantics { if (frame != null) contentDescription = reviewDescription },
                    contentAlignment = Alignment.Center) {
                    frame?.let { FrameImage(it) } ?: Text(stringResource(R.string.live_original_saved_tap), color = Muted)
                    if (viewfinder) {
                        Text(reviewDescription, Modifier.align(Alignment.TopStart).padding(8.dp)
                            .background(Color.Black.copy(.78f), ButtonShape).padding(horizontal = 10.dp, vertical = 5.dp),
                            color = White, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (issue != null) Row(Modifier.align(Alignment.BottomCenter).padding(6.dp)
                            .background(Color.Black.copy(.85f), ButtonShape).padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(issue, Modifier.weight(1f).padding(vertical = 6.dp), color = Amber,
                                fontSize = 12.sp, lineHeight = 17.sp)
                            if (retry != null) TextButton(retry) { Text(stringResource(R.string.action_retry_live)) }
                        }
                    }
                }
            }
            showLive -> live?.let {
                Image(it.asImageBitmap(), stringResource(R.string.live_view_description),
                    Modifier.fillMaxSize().clickable(onClickLabel = stringResource(
                        if (controls) R.string.live_hide_controls else R.string.live_show_controls)) {
                        controls = !controls
                    }, contentScale = ContentScale.Fit)
            }
            else -> MonitorStatus(link, issue, progress, paused, opts, vm::connect,
                if (tether) disconnect else vm::disconnect, retry, gallery, vm::mode)
        }
    }
    if (clean) {
        if (recent && thumbnail != null) {
            SavedThumbnail(thumbnail, preview, Modifier.align(Alignment.TopEnd).padding(10.dp))
        }
        Row(Modifier.align(Alignment.TopStart).padding(10.dp).background(Color.Black.copy(.55f), ButtonShape)
            .padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(Green, CircleShape))
            Text(stringResource(R.string.live_view), Modifier.padding(start = 6.dp), fontSize = 12.sp, lineHeight = 16.sp)
        }
        val warning = tether && camera != null
        if (warning || link.transferIssue != null || paused || manual) {
            Column(Modifier.align(Alignment.BottomCenter).padding(8.dp).background(Color.Black.copy(.75f), ButtonShape)
                .padding(horizontal = 12.dp, vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (warning) CameraWarning(camera)
                if (link.transferIssue != null) {
                    TextButton(tasks) { Text(stringResource(R.string.monitor_issue_tasks, link.transferIssue),
                        color = Amber, fontSize = 13.sp) }
                } else if (paused || manual) {
                    TextButton(if (paused) vm::pause else gallery) {
                        Text(stringResource(if (paused) R.string.transfer_paused_resume else R.string.transfer_auto_off_manual))
                    }
                }
            }
        }
        return
    }
    val strip = if (split) Modifier.padding(end = endInset).width(barWidth).padding(horizontal = 8.dp)
        else Modifier.fillMaxWidth()
    Row(Modifier.align(Alignment.TopEnd).then(strip).height(56.dp).padding(end = if (split) 0.dp else 10.dp + endInset),
        horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        camera?.battery?.let { Text("$it%", color = Muted, fontSize = 13.sp) }
        IconButton(gallery) { Icon(Icons.Outlined.PhotoLibrary, stringResource(R.string.tab_camera), tint = White) }
        menu()
    }
    val anchor = if (split) Modifier.align(Alignment.TopEnd).then(strip).padding(top = 56.dp)
        else Modifier.align(Alignment.TopStart).padding(start = 20.dp)
    Box(anchor.height(52.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.clip(ButtonShape).clickable(onClick = disconnect).padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).background(Green, CircleShape))
            Text(stringResource(when {
                photo?.sourceIncomplete() == true -> R.string.verified_disk_only
                photo != null -> R.string.verified_original
                showLive -> R.string.live_view
                link.photosOnly -> R.string.mode_instant
                tether -> R.string.mode_tether
                else -> R.string.mode_reader
            }), Modifier.padding(start = 7.dp), color = White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Icon(Icons.Outlined.ExpandMore, stringResource(R.string.action_disconnect_connection), Modifier.size(18.dp), tint = Muted)
        }
    }
    val panel = if (split) strip.fillMaxHeight().padding(top = 108.dp)
        else strip.heightIn(max = panelHeight).padding(horizontal = 18.dp)
    Column(Modifier.align(Alignment.BottomEnd).then(panel).verticalScroll(remember { ScrollState(0) })
        .padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (tether && camera != null) CameraWarning(camera)
        val p = progress
        if (link.transferIssue != null && p == null) {
            TextButton(tasks) {
                Text(stringResource(R.string.monitor_issue_tasks, link.transferIssue), color = Amber, fontSize = 13.sp,
                    lineHeight = 18.sp, textAlign = TextAlign.Center)
            }
        }
        if (p != null) {
            TextButton(tasks) {
                val readings = listOfNotNull(p.ratio?.let { "${(it * 100).toInt()}%" },
                    p.bytesPerSecond?.let { "${rate(it)} MB/s" }).joinToString(" · ")
                val caption = if (photo == null) readings.ifEmpty { stringResource(R.string.action_view_tasks) }
                    else listOf(p.name, stringResource(p.stage.titleRes), readings).filter { it.isNotBlank() }.joinToString("\n")
                Text(caption, color = White, fontSize = 13.sp, lineHeight = 19.sp, textAlign = TextAlign.Center)
            }
            ProgressLine(p)
        } else if (paused || manual) {
            TextButton(if (paused) vm::pause else gallery) {
                Text(stringResource(if (paused) R.string.transfer_paused_resume else R.string.transfer_auto_off_manual),
                    textAlign = TextAlign.Center)
            }
        }
        if (photo != null) {
            Text(photo.original, fontSize = 13.sp, color = White, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.clickable { preview(photo.sha256) })
            if (photo.sourceIncomplete())
                Text(localizedSourceCheck(photo.sourceCheck), fontSize = 12.sp, color = Amber, textAlign = TextAlign.Center)
            Column(Modifier.fillMaxWidth().clip(ButtonShape).background(Raised)
                .clickable { preview(photo.sha256) }.padding(horizontal = 9.dp, vertical = 6.dp)) {
                ExposureStrip(frame, Modifier.fillMaxWidth(), vertical = true)
            }
            Text(stringResource(R.string.monitor_zoom_hint), color = Muted, fontSize = 11.sp, textAlign = TextAlign.Center)
        }
        if (thumbnail != null) {
            SavedThumbnail(thumbnail, preview, Modifier)
            if (thumbnail.sourceIncomplete()) Text(localizedSourceCheck(thumbnail.sourceCheck),
                fontSize = 12.sp, color = Amber, textAlign = TextAlign.Center)
        }
        if (photo != null && issue != null && !viewfinder) {
            if (retry != null) TextButton(retry) {
                Text(stringResource(R.string.monitor_issue_retry_live, issue), color = Amber, fontSize = 12.sp, textAlign = TextAlign.Center)
            } else Text(issue, color = Amber, fontSize = 12.sp, textAlign = TextAlign.Center)
        }
        if (photo != null && !tether) Text(stringResource(R.string.reader_no_live_banner),
            color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center)
        Text(stringResource(R.string.monitor_disconnect_steps), color = Dim, fontSize = 11.sp,
            lineHeight = 16.sp, textAlign = TextAlign.Center)
    }
}

@Composable private fun InstantPhoto(
    vm: MainViewModel, photo: Photo, image: Preview, link: LinkState, progress: Progress?, paused: Boolean,
    disconnect: () -> Unit, preview: (String) -> Unit, tasks: () -> Unit, menu: @Composable () -> Unit
) {
    val fill by vm.fillCaptures.collectAsStateWithLifecycle()
    val open = { preview(photo.sha256) }
    val shade = Color.Black.copy(.76f)
    val picture: @Composable (Modifier) -> Unit = { modifier ->
        ZoomPhoto(photo, image, false, null, modifier, open, fillScreen = fill,
            label = stringResource(R.string.live_review_description, photo.original))
    }
    val controls: @Composable ColumnScope.() -> Unit = {
        Row(Modifier.fillMaxWidth().background(shade)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(disconnect) {
                Text(stringResource(if (photo.sourceIncomplete()) R.string.verified_disk_only else R.string.verified_original),
                    color = if (photo.sourceIncomplete()) Amber else Green, fontSize = 13.sp)
                Icon(Icons.Outlined.ExpandMore, stringResource(R.string.action_disconnect_connection), Modifier.size(18.dp))
            }
            Text(photo.original, Modifier.weight(1f).clickable(onClick = open).padding(horizontal = 8.dp),
                color = White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton({ vm.fillCaptures.value = !fill }) {
                Icon(if (fill) Icons.Outlined.FitScreen else Icons.Outlined.Fullscreen, null, Modifier.size(18.dp))
                Text(stringResource(if (fill) R.string.photo_fit else R.string.photo_fill), Modifier.padding(start = 5.dp))
            }
            menu()
        }
        if (fill) Spacer(Modifier.weight(1f))
        else picture(Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(
            WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)))
        Column(Modifier.fillMaxWidth().background(shade)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = 12.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            link.camera?.let { CameraWarning(it) }
            if (progress != null) {
                val percent = progress.ratio?.let { "  ${(it * 100).toInt()}%" }.orEmpty()
                Text("${progress.name}  ·  ${stringResource(progress.stage.titleRes)}$percent",
                    Modifier.clickable(onClick = tasks), fontSize = 12.sp, lineHeight = 16.sp, color = White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                ProgressLine(progress)
            }
            link.transferIssue?.let {
                Text(stringResource(R.string.monitor_issue_tasks, it), Modifier.clickable(onClick = tasks),
                    color = Amber, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (paused) Text(stringResource(R.string.transfer_paused_resume), Modifier.clickable(onClick = vm::pause),
                color = Green, fontSize = 13.sp, lineHeight = 18.sp)
            if (photo.sourceIncomplete()) Text(localizedSourceCheck(photo.sourceCheck), color = Amber,
                fontSize = 12.sp, lineHeight = 16.sp)
            ExposureStrip(image.frame)
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // Fill can extend behind the overlays. Fit keeps all four edges unobstructed.
        if (fill) picture(Modifier.fillMaxSize())
        Column(Modifier.fillMaxSize(), content = controls)
    }
}

@Composable private fun SavedThumbnail(photo: Photo, preview: (String) -> Unit, modifier: Modifier) {
    val description = stringResource(R.string.live_review_description, photo.original)
    key(photo.sha256) {
        Row(modifier.widthIn(max = 168.dp).clip(ButtonShape).background(Color.Black.copy(.78f))
            .clickable { preview(photo.sha256) }.semantics { contentDescription = description }
            .padding(5.dp), verticalAlignment = Alignment.CenterVertically) {
            LocalThumb(photo, Modifier.size(44.dp).clip(ButtonShape))
            Column(Modifier.padding(start = 6.dp)) {
                Text(photo.original, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = White)
                val incomplete = photo.sourceIncomplete()
                Text(stringResource(if (incomplete) R.string.verified_disk_only else R.string.verified_original),
                    fontSize = 11.sp, lineHeight = 14.sp, color = if (incomplete) Amber else Green)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun CameraWarning(camera: CameraInfo, viewer: Boolean = false) {
    val buffer = when {
        camera.bufferFree == 0 -> stringResource(if (viewer) R.string.viewer_buffer_full else R.string.monitor_buffer_full)
        camera.bufferFree != null && camera.bufferFree <= 2 ->
            stringResource(if (viewer) R.string.viewer_buffer_low else R.string.monitor_buffer_low, camera.bufferFree)
        camera.releaseStills && camera.releasedFiles > 0 -> stringResource(R.string.still_released_count,
            camera.releasedFiles, camera.bufferFree?.toString() ?: "—")
        camera.releaseStills -> stringResource(R.string.still_active, camera.bufferFree?.toString() ?: "—")
        camera.looksTethered() && camera.bufferFree != null -> stringResource(R.string.still_inactive, camera.bufferFree)
        else -> null
    }
    val warning = when {
        camera.mediaRecord == 4 -> stringResource(R.string.monitor_media_none)
        camera.mediaRecord == 3 -> stringResource(R.string.monitor_media_jpeg)
        camera.mediaRecord == 2 -> stringResource(R.string.monitor_media_raw)
        camera.mediaRecord == 1 -> stringResource(R.string.monitor_media_raw_jpeg)
        else -> stringResource(R.string.monitor_media_unknown)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)) {
        Text(warning + if (camera.priority == 2) stringResource(R.string.monitor_priority_usb) else "",
            color = Amber, fontSize = 12.sp, lineHeight = 18.sp, textAlign = TextAlign.Center)
        if (buffer != null) Text(buffer, color = if (camera.releaseStills && (camera.bufferFree ?: 0) > 2) Green else Amber,
            fontSize = 12.sp, lineHeight = 18.sp, textAlign = TextAlign.Center)
    }
}

@Composable internal fun MonitorStatus(
    link: LinkState, issue: String?, progress: Progress?, paused: Boolean, opts: Options,
    connect: () -> Unit, cancel: () -> Unit, retryLive: (() -> Unit)?, gallery: () -> Unit,
    switchMode: (Mode) -> Unit,
) {
    val problem = link.phase == Phase.ERROR || issue != null
    val reading = link.sessionMode == Mode.READER
    val title = when (link.phase) {
        Phase.IDLE -> stringResource(R.string.status_disconnected)
        Phase.PERMISSION -> stringResource(R.string.status_permission_title)
        Phase.CONFIRM -> stringResource(R.string.status_confirm_title)
        Phase.OPENING -> stringResource(R.string.status_opening_title)
        Phase.CLOSING -> stringResource(R.string.status_closing_title)
        Phase.RECONNECTING -> link.message
        Phase.SCANNING -> stringResource(R.string.status_scanning_title)
        Phase.ERROR -> stringResource(R.string.status_error_title)
        Phase.READY -> when {
            progress != null -> stringResource(progress.stage.titleRes)
            reading -> stringResource(R.string.status_reader_connected)
            issue != null -> stringResource(if (link.liveSupported) R.string.status_live_interrupted else R.string.status_live_unavailable)
            link.liveSupported -> stringResource(R.string.status_obtaining_live)
            else -> stringResource(R.string.status_waiting_shutter)
        }
    }
    val detail = when (link.phase) {
        Phase.IDLE -> link.message.ifBlank { stringResource(R.string.status_idle_detail) }
        Phase.PERMISSION -> stringResource(R.string.status_permission_detail)
        Phase.CONFIRM -> stringResource(R.string.status_confirm_detail)
        Phase.OPENING -> stringResource(R.string.status_opening_detail)
        Phase.CLOSING -> if (progress == null) link.message else stringResource(R.string.status_closing_processing,
            stringResource(progress.stage.titleRes))
        Phase.RECONNECTING -> link.reason ?: stringResource(R.string.status_reconnect_detail)
        Phase.SCANNING -> if (link.total > 0) "${link.scanned} / ${link.total}" else stringResource(R.string.status_scanning_wait)
        Phase.ERROR -> link.message.ifBlank { stringResource(R.string.status_error_detail) }
        Phase.READY -> when {
            progress != null -> progress.name
            reading -> stringResource(R.string.status_reader_no_live_detail)
            issue != null -> "$issue\n" + stringResource(when {
                paused -> R.string.status_photos_paused
                !opts.auto || opts.rule == Selection.MANUAL -> R.string.status_manual_import
                else -> R.string.status_can_receive_originals
            })
            link.liveSupported -> stringResource(R.string.status_leave_camera_menu)
            paused -> stringResource(R.string.status_photos_paused)
            !opts.auto || opts.rule == Selection.MANUAL -> stringResource(R.string.status_no_live_manual_import)
            !opts.autoPreview -> stringResource(R.string.status_no_live_auto_preview_off)
            else -> stringResource(R.string.status_no_live_auto_preview)
        }
    }
    val idle = link.phase == Phase.IDLE && link.message.isBlank()
    val detect = if (idle) Modifier.clickable(onClickLabel = stringResource(R.string.action_redetect), onClick = connect) else Modifier
    Column(Modifier.widthIn(max = 510.dp).fillMaxWidth().verticalScroll(rememberScrollState()).then(detect)
        .padding(horizontal = 20.dp, vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally) {
        val color = if (problem) Amber else Green
        Box(Modifier.size(66.dp, 44.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val r = 9.dp.toPx()
                for (x in listOf(0f, size.width)) for (y in listOf(0f, size.height)) {
                    val corner = Offset(x, y)
                    drawLine(color, corner, corner + Offset(if (x == 0f) r else -r, 0f), 1.5.dp.toPx(), StrokeCap.Square)
                    drawLine(color, corner, corner + Offset(0f, if (y == 0f) r else -r), 1.5.dp.toPx(), StrokeCap.Square)
                }
            }
            if (link.busy || progress != null) CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp)
            else Icon(when {
                problem -> Icons.Outlined.WarningAmber
                else -> Icons.Outlined.PhotoCamera
            }, null, Modifier.size(26.dp), tint = if (problem) Amber else White)
        }
        Text(title, Modifier.padding(top = 20.dp), color = White, fontWeight = FontWeight.Medium,
            fontSize = 23.sp, letterSpacing = if (idle) 2.sp else .4.sp, textAlign = TextAlign.Center)
        Text(detail, Modifier.padding(top = 8.dp), color = if (problem) Amber else Muted,
            fontSize = 14.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        when {
            idle -> Unit
            link.phase == Phase.IDLE || link.phase == Phase.ERROR -> Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                TextButton(connect) {
                    Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                    Text(stringResource(if (problem) R.string.connection_reconnect else R.string.action_redetect),
                        Modifier.padding(start = 6.dp))
                }
                link.suggestedMode?.let { mode ->
                    TextButton({ switchMode(mode) }) {
                        Text(stringResource(R.string.action_switch_mode, stringResource(mode.titleRes)))
                    }
                }
            }
            link.busy && !link.connected && link.phase != Phase.CLOSING -> TextButton(cancel) {
                Text(stringResource(R.string.connection_cancel))
            }
            issue != null && retryLive != null -> TextButton(retryLive) { Text(stringResource(R.string.action_retry_live)) }
            reading && link.connected && progress == null -> TextButton(gallery) {
                Text(stringResource(R.string.action_view_camera_gallery))
            }
        }
    }
}
