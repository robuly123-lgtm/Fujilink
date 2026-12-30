package studio.fujilink.ui

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import studio.fujilink.MainViewModel
import studio.fujilink.R
import studio.fujilink.core.*
import studio.fujilink.data.*
import studio.fujilink.preview.PhotoDecoder

@Composable private fun Thumb(bitmap: Bitmap?, type: String, modifier: Modifier) {
    Box(modifier.background(Raised), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(type, color = Dim, fontWeight = FontWeight.Medium, fontSize = 12.sp)
    }
}

@Composable internal fun LocalThumb(photo: Photo, modifier: Modifier) {
    val resolver = LocalContext.current.contentResolver
    val image by produceState<Bitmap?>(null, photo.sha256) {
        value = null
        value = PhotoDecoder.thumb(resolver, photo)
    }
    Thumb(image, extension(photo.original), modifier)
}

@Composable private fun CameraThumb(vm: MainViewModel, p: RemotePhoto, modifier: Modifier) {
    val image by produceState<Bitmap?>(null, p) {
        value = null
        value = PhotoDecoder.remote(p.key()) { vm.thumb(p) }
    }
    Thumb(image, extension(p.name), modifier)
}

@Composable internal fun CameraGallery(vm: MainViewModel, link: LinkState, connect: () -> Unit, tasks: () -> Unit) {
    val catalog by vm.remote.collectAsStateWithLifecycle()
    val known by vm.known.collectAsStateWithLifecycle()
    val stores = link.camera?.readableStores().orEmpty()
    var slot by remember(link.usbName) { mutableStateOf<Int?>(null) }
    val selected = remember(link.usbName) { mutableStateMapOf<String, Boolean>() }
    val showing = remember(slot, catalog) { catalog.filter { slot == null || it.storage == slot } }
    Column(Modifier.fillMaxSize()) {
        if (!link.connected) {
            Empty(Icons.Outlined.SdCard, stringResource(R.string.gallery_disconnected_title),
                stringResource(R.string.gallery_disconnected_hint),
                Modifier.weight(1f), stringResource(R.string.action_go_connect), connect)
            return
        }
        if (stores.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(slot == null, { slot = null }, { Text(stringResource(R.string.gallery_filter_all)) })
                stores.forEachIndexed { i, s ->
                    FilterChip(slot == s.id, { slot = s.id }, { Text(stringResource(R.string.gallery_store, i + 1)) })
                }
            }
        }
        if (link.phase == Phase.SCANNING) {
            Text(stringResource(R.string.gallery_scanning, link.scanned, link.total), fontSize = 13.sp, color = Muted)
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
        }
        if (showing.isEmpty()) {
            Empty(Icons.Outlined.Collections, stringResource(R.string.gallery_empty_title), stringResource(when {
                link.phase == Phase.SCANNING -> R.string.gallery_reading
                link.sessionMode == Mode.TETHER -> R.string.gallery_tether_empty
                else -> R.string.gallery_reader_empty
            }), Modifier.weight(1f))
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(pluralStringResource(R.plurals.gallery_original_count, showing.size, showing.size),
                    color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton({
                    if (selected.isNotEmpty()) selected.clear()
                    else showing.forEach { if (it.key() !in known) selected[it.key()] = true }
                }) { Text(stringResource(if (selected.isEmpty()) R.string.action_select_unseen else R.string.action_clear_selection)) }
            }
            LazyVerticalGrid(GridCells.Adaptive(102.dp), Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(bottom = 12.dp)) {
                items(showing, key = { it.handle }) { photo ->
                    val key = remember(photo) { photo.key() }
                    val on = selected[key] == true
                    Column(Modifier.clickable { if (on) selected.remove(key) else selected[key] = true }) {
                        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(ButtonShape)
                            .then(if (on) Modifier.border(2.dp, Green, ButtonShape) else Modifier)) {
                            CameraThumb(vm, photo, Modifier.fillMaxSize())
                            Icon(if (on) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                stringResource(if (on) R.string.content_selected else R.string.action_select),
                                Modifier.align(Alignment.TopEnd).padding(6.dp)
                                    .size(20.dp).background(Color.Black.copy(.45f), CircleShape),
                                tint = if (on) Green else White)
                            if (key in known) Label(stringResource(R.string.label_imported), Modifier.align(Alignment.BottomStart))
                        }
                        Text(photo.name, color = if (on) Green else White, maxLines = 1, fontSize = 11.sp,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
                        Text(bytes(photo.bytes), color = Muted, fontSize = 11.sp)
                    }
                }
            }
            if (selected.isNotEmpty()) Primary(stringResource(R.string.action_import_selected, selected.size), Icons.Outlined.Download,
                Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                vm.import(selected.keys.toSet())
                selected.clear()
                tasks()
            }
        }
    }
}

@Composable private fun Label(text: String, modifier: Modifier = Modifier) {
    Text(text, fontSize = 10.sp, lineHeight = 13.sp, fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(6.dp).background(Color.Black.copy(.67f), RoundedCornerShape(5.dp))
            .padding(horizontal = 5.dp, vertical = 3.dp))
}

@Composable internal fun Album(photos: List<Photo>, favorites: Boolean, open: (String) -> Unit, emptyAction: () -> Unit) {
    val showing = remember(favorites, photos) { if (favorites) photos.filter { it.favorite } else photos }
    Column(Modifier.fillMaxSize()) {
        if (showing.isEmpty()) {
            Empty(if (favorites) Icons.Outlined.FavoriteBorder else Icons.Outlined.CropOriginal,
                stringResource(if (favorites) R.string.album_favorites_empty_title else R.string.album_empty_title),
                stringResource(if (favorites) R.string.album_favorites_empty_hint else R.string.album_empty_hint),
                Modifier.weight(1f), stringResource(if (favorites) R.string.action_view_all else R.string.action_go_connect),
                emptyAction)
            return
        }
        Text(pluralStringResource(if (favorites) R.plurals.album_count_favorites else R.plurals.album_count_imported,
            showing.size, showing.size), color = Muted, fontSize = 13.sp,
            modifier = Modifier.padding(bottom = 14.dp))
        LazyVerticalGrid(GridCells.Adaptive(104.dp), verticalArrangement = Arrangement.spacedBy(5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp), contentPadding = PaddingValues(bottom = 12.dp)) {
            items(showing, key = { it.sha256 }) { photo ->
                Box(Modifier.aspectRatio(1f).clip(ButtonShape).clickable { open(photo.sha256) }) {
                    LocalThumb(photo, Modifier.fillMaxSize())
                    Label(extension(photo.original), Modifier.align(Alignment.BottomStart))
                    if (photo.favorite) Icon(Icons.Filled.Favorite, stringResource(R.string.content_favorite),
                        Modifier.align(Alignment.TopEnd).padding(6.dp).size(17.dp), tint = White)
                    if (photo.stars > 0) Label("★ ${photo.stars}", Modifier.align(Alignment.BottomEnd))
                }
            }
        }
    }
}

@Composable internal fun ProgressLine(p: Progress, modifier: Modifier = Modifier) {
    val ratio = p.ratio
    val style = modifier.fillMaxWidth().height(4.dp).clip(CircleShape)
    if (ratio == null) LinearProgressIndicator(style, trackColor = Raised)
    else LinearProgressIndicator({ ratio }, style, trackColor = Raised, drawStopIndicator = {})
}

@Composable internal fun QueuePage(
    vm: MainViewModel, link: LinkState, tasks: List<TransferTask>, photos: List<Photo>,
    open: (String) -> Unit, gallery: () -> Unit
) {
    val progress by vm.progress.collectAsStateWithLifecycle()
    val paused by vm.paused.collectAsStateWithLifecycle()
    val saved by vm.settings.collectAsStateWithLifecycle()
    val opts = saved.forSession(link.photosOnly && link.connected, link.verifiedTransfer && link.connected)
    Column(Modifier.fillMaxSize()) {
        if (tasks.isEmpty() && photos.isEmpty()) {
            Empty(Icons.Outlined.SwapVert, stringResource(R.string.queue_empty_title),
                stringResource(R.string.queue_empty_hint),
                Modifier.weight(1f), stringResource(R.string.action_view_camera_gallery), gallery)
            return
        }
        if (paused) Text(stringResource(if (progress == null) R.string.queue_paused else R.string.queue_pausing_current),
            color = Amber, fontSize = 13.sp)
        LazyColumn(contentPadding = PaddingValues(bottom = 15.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (tasks.isNotEmpty()) {
                item { Section(stringResource(R.string.queue_section_pending, tasks.size)) }
                items(tasks, key = { "t${it.key}" }) { t ->
                    val p = progress?.takeIf { it.key == t.key }
                    val obj = t.remote
                    val state = when {
                        p != null -> if (p.attempt > 1) stringResource(R.string.queue_state_attempt,
                            stringResource(p.stage.titleRes), p.attempt) else stringResource(p.stage.titleRes)
                        t.error != null -> t.error
                        !link.connected || link.camera?.identity != obj.camera -> stringResource(R.string.queue_wait_camera)
                        paused -> stringResource(R.string.queue_state_paused)
                        !t.manual && (!opts.auto || opts.rule == Selection.MANUAL) -> stringResource(R.string.queue_wait_auto)
                        !t.manual && !t.newCapture && opts.rule == Selection.NEW -> stringResource(R.string.queue_state_new_only)
                        !t.manual && obj.kind()?.let { !opts.filter.accepts(it) } == true -> stringResource(R.string.queue_state_filtered)
                        else -> stringResource(R.string.queue_wait_transfer)
                    }
                    PanelBox {
                        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
                            CameraThumb(vm, obj, Modifier.size(58.dp).clip(ButtonShape))
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(obj.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${extension(obj.name)}  ·  ${bytes(obj.bytes)}", fontSize = 12.sp, color = Muted)
                                Text(state, fontSize = 12.sp, color = if (t.error != null) Error else if (p != null) Green else Muted)
                            }
                            if (t.error != null || (!t.manual && p == null && !opts.accepts(obj, t.newCapture)))
                                IconButton({ vm.retry(t) }) { Icon(Icons.Outlined.Refresh, stringResource(R.string.action_retry), tint = Green) }
                            if (t.error != null) IconButton({ vm.dismiss(t) }) {
                                Icon(Icons.Outlined.Close, stringResource(R.string.action_dismiss_failed), tint = Muted,
                                    modifier = Modifier.size(20.dp))
                            }
                        }
                        if (p != null) {
                            Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) {
                                ProgressLine(p)
                                if (p.ratio != null) {
                                    val summary = "${if (p.bytes == 0L) "0 B" else bytes(p.bytes)} / ${bytes(p.total)}  ·  " +
                                        "${p.ratio?.let { "${(it*100).toInt()}%" } ?: "—"}  ·  ${rate(p.bytesPerSecond)} MB/s"
                                    Text(p.secondsLeft?.let { stringResource(R.string.queue_progress_eta, summary, it) } ?: summary,
                                        modifier = Modifier.padding(top = 9.dp), color = Muted, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
            if (photos.isNotEmpty()) item { Section(stringResource(R.string.queue_section_verified, photos.size)) }
            items(photos, key = { it.sha256 }) { photo ->
                Row(Modifier.fillMaxWidth().clip(ButtonShape).background(Panel).clickable { open(photo.sha256) }
                    .padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    LocalThumb(photo, Modifier.size(60.dp).clip(ButtonShape))
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(photo.original, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val speed = if (photo.elapsedMs > 0) rate(photo.bytes * 1000 / photo.elapsedMs) else "—"
                        Text("${bytes(photo.bytes)} · $speed MB/s · ${displayDate(photo.importedAt, "MM-dd HH:mm")}",
                            color = Muted, fontSize = 11.sp)
                        Text(stringResource(R.string.queue_verified_line, localizedSourceCheck(photo.sourceCheck)),
                            color = if (photo.sourceIncomplete()) Amber else Green, fontSize = 11.sp)
                    }
                    if (photo.sourceIncomplete())
                        Icon(Icons.Outlined.WarningAmber, stringResource(R.string.content_source_incomplete),
                            tint = Amber, modifier = Modifier.size(19.dp))
                    else Icon(Icons.Outlined.CheckCircle, stringResource(R.string.content_verification_complete),
                        tint = Green, modifier = Modifier.size(19.dp))
                }
            }
        }
    }
}
