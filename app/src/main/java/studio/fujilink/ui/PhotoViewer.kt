package studio.fujilink.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.graphics.withMatrix
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import studio.fujilink.MainViewModel
import studio.fujilink.R
import studio.fujilink.core.Mode
import studio.fujilink.data.Photo
import studio.fujilink.preview.*
import kotlin.math.*

private data class DetailTile(val rect: Rect, val bitmap: Bitmap)
private val photoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

private fun DrawScope.drawFrame(
    frame: Frame, transform: Matrix, extra: DetailTile? = null, mask: Bitmap? = null
) {
    val dest = RectF(0f, 0f, frame.width.toFloat(), frame.height.toFloat())
    val canvas = drawContext.canvas.nativeCanvas
    canvas.withMatrix(transform) {
        drawBitmap(frame.bitmap, null, dest, photoPaint)
        if (extra != null) drawBitmap(extra.bitmap, null, extra.rect, photoPaint)
        if (mask != null) drawBitmap(mask, null, dest, photoPaint)
    }
}

@Composable internal fun FrameImage(frame: Frame) {
    Canvas(Modifier.fillMaxSize()) {
        val scale = min(size.width / frame.displayWidth, size.height / frame.displayHeight)
        drawFrame(frame, frame.matrix(center.x, center.y, scale))
    }
}

@Composable private fun ExposureMetric(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Muted, fontSize = 11.sp, lineHeight = 17.sp)
        Text(value, Modifier.padding(start = 5.dp), color = White, fontSize = 14.sp, lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ExposureStrip(frame: Frame?, modifier: Modifier = Modifier, vertical: Boolean = false) {
    val info = remember(frame) { exposureInfo(frame) }
    val shutter = stringResource(R.string.meta_shutter)
    val aperture = stringResource(R.string.meta_aperture)
    val items = listOf(aperture to (info.aperture ?: "—"), shutter to (info.shutter ?: "—"),
        "ISO" to (info.iso ?: "—"), stringResource(R.string.meta_film_simulation) to (info.film ?: "—"))
    if (vertical) Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        items.forEach { (label, value) -> ExposureMetric(label, value) }
    } else FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        items.forEach { (label, value) -> ExposureMetric(label, value) }
    }
}

@Composable internal fun ImmersiveBars() {
    val view = LocalView.current
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        val insets = WindowCompat.getInsetsController(window, view)
        val old = insets.systemBarsBehavior
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            insets.systemBarsBehavior = old
            insets.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun PhotoViewer(
    vm: MainViewModel, photos: List<Photo>, hash: String, select: (String) -> Unit, exit: () -> Unit
) {
    val index = photos.indexOfFirst { it.sha256 == hash }.coerceAtLeast(0)
    val photo = photos[index]
    val resolver = LocalContext.current.contentResolver
    val link by vm.link.collectAsStateWithLifecycle()
    ImmersiveBars()
    var controls by rememberSaveable { mutableStateOf(true) }
    var sheet by remember { mutableStateOf("") }
    var grid by rememberSaveable { mutableStateOf(false) }
    var histogram by rememberSaveable { mutableStateOf(false) }
    var highlight by rememberSaveable { mutableStateOf(false) }
    var shadow by rememberSaveable { mutableStateOf(false) }
    var comparison by rememberSaveable { mutableStateOf<String?>(null) }
    val other = photos.firstOrNull { it.sha256 == comparison && it.sha256 != photo.sha256 }
    val preview by key(photo.sha256) {
        produceState<Preview>(Preview(null, true)) {
            value = Preview(PhotoDecoder.frame(resolver, photo), false)
        }
    }
    val frame = preview.frame
    val analysis by produceState<Analysis?>(null, frame, histogram, highlight, shadow) {
        value = null
        val bitmap = frame?.bitmap
        if (bitmap != null && (histogram || highlight || shadow)) {
            value = withContext(Dispatchers.Default) { analyze(bitmap, highlight, shadow) }
        }
    }
    BackHandler { if (other != null) comparison = null else exit() }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
        val landscape = maxWidth > maxHeight
        val toggle = { controls = !controls }
        if (other != null) {
            val second by key(other.sha256) {
                produceState<Preview>(Preview(null, true)) {
                    value = Preview(PhotoDecoder.frame(resolver, other), false)
                }
            }
            if (landscape) {
                Row(Modifier.fillMaxSize()) {
                    ZoomPhoto(photo, preview, grid, analysis?.mask, Modifier.weight(1f).fillMaxHeight(), toggle)
                    VerticalDivider(color = Divider)
                    ZoomPhoto(other, second, grid, null, Modifier.weight(1f).fillMaxHeight(), toggle)
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    ZoomPhoto(photo, preview, grid, analysis?.mask, Modifier.weight(1f).fillMaxWidth(), toggle)
                    HorizontalDivider(color = Divider)
                    ZoomPhoto(other, second, grid, null, Modifier.weight(1f).fillMaxWidth(), toggle)
                }
            }
        } else ZoomPhoto(photo, preview, grid, analysis?.mask, Modifier.fillMaxSize(), toggle) { step ->
            photos.getOrNull(index + step)?.let { select(it.sha256) }
        }
        if (histogram) analysis?.let {
            Histogram(it, Modifier.align(Alignment.TopEnd).padding(top = if (controls) 70.dp else 14.dp, end = 14.dp))
        }
        frame?.let {
            ExposureStrip(it, Modifier.align(Alignment.TopStart).padding(start = 14.dp, top = if (controls) 70.dp else 14.dp)
                .clip(ButtonShape).background(Color.Black.copy(.72f)).padding(horizontal = 10.dp, vertical = 6.dp))
        }
        val camera = link.camera
        if (link.connected && link.sessionMode == Mode.TETHER && camera != null) {
            Box(Modifier.align(Alignment.BottomCenter).padding(bottom = if (controls) 78.dp else 18.dp)
                .background(Color.Black.copy(.8f), ButtonShape).padding(horizontal = 12.dp, vertical = 5.dp)) {
                CameraWarning(camera, viewer = true)
            }
        }
        if (controls) {
            Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(
                listOf(Color.Black.copy(.9f), Color.Transparent))).padding(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(exit) { Icon(Icons.Outlined.Close, stringResource(R.string.action_close_preview)) }
                Column(Modifier.weight(1f)) {
                    Text(photo.original, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 15.sp,
                        fontWeight = FontWeight.Medium)
                    Text(other?.let { stringResource(R.string.viewer_compare_name, it.original) }
                        ?: "${index+1} / ${photos.size}   ·   ${bytes(photo.bytes)}",
                        fontSize = 11.sp, color = Muted, maxLines = 1)
                }
                IconButton({ vm.favorite(photo) }) {
                    Icon(if (photo.favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                        stringResource(R.string.action_favorite), tint = if (photo.favorite) Green else White)
                }
                IconButton({ sheet = "data" }) { Icon(Icons.Outlined.Info, stringResource(R.string.content_photo_options)) }
            }
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(
                listOf(Color.Transparent, Color.Black.copy(.92f)))).padding(vertical = 12.dp, horizontal = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                IconButton({ sheet = "rating" }) {
                    Icon(if (photo.stars > 0) Icons.Filled.Star else Icons.Outlined.StarBorder,
                        stringResource(R.string.sheet_rating_title), tint = if (photo.stars > 0) Amber else White)
                }
                IconButton({ histogram = !histogram }) {
                    Icon(Icons.Outlined.BarChart, stringResource(R.string.content_rgb_histogram),
                        tint = if (histogram) Green else White)
                }
                IconButton({ grid = !grid }) {
                    Icon(Icons.Outlined.GridOn, stringResource(R.string.content_rule_of_thirds),
                        tint = if (grid) Green else White)
                }
                IconButton({ sheet = "clipping" }) {
                    Icon(Icons.Outlined.Contrast, stringResource(R.string.sheet_clipping_title),
                        tint = if (shadow || highlight) Green else White)
                }
                IconButton({ if (other == null) sheet = "compare" else comparison = null }, enabled = photos.size > 1) {
                    Icon(Icons.Outlined.Compare, stringResource(R.string.content_compare_photos),
                        tint = if (other != null) Green else LocalContentColor.current)
                }
            }
        }
    }
    if (sheet.isNotEmpty()) ModalBottomSheet(onDismissRequest = { sheet = "" },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Panel) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 19.dp).navigationBarsPadding().padding(bottom = 24.dp)) {
            when (sheet) {
                "rating" -> {
                    Text(stringResource(R.string.sheet_rating_title), fontSize = 19.sp)
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        for (i in 1..5) IconButton({
                            vm.rate(photo, if (photo.stars == i) 0 else i)
                            sheet = ""
                        }) {
                            Icon(if (i <= photo.stars) Icons.Filled.Star else Icons.Outlined.StarBorder,
                                pluralStringResource(R.plurals.content_rating_stars, i, i), Modifier.size(34.dp),
                                tint = if (i <= photo.stars) Amber else Muted)
                        }
                    }
                }
                "data" -> {
                    Text(stringResource(R.string.sheet_photo_info_title), fontWeight = FontWeight.Bold, fontSize = 19.sp)
                    val details = remember(frame, photo) { metadata(frame, photo) }
                    SelectionContainer {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 14.dp)) {
                            for ((key, value) in details) {
                                Row(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                                    Text(key, Modifier.width(104.dp), fontSize = 13.sp, color = Muted)
                                    Text(value, Modifier.weight(1f), fontSize = 14.sp)
                                }
                            }
                        }
                    }
                }
                "clipping" -> {
                    Text(stringResource(R.string.sheet_clipping_title), fontSize = 19.sp)
                    SwitchRow(stringResource(R.string.clipping_highlights), highlight) { highlight = it }
                    SwitchRow(stringResource(R.string.clipping_shadows), shadow) { shadow = it }
                    Text(stringResource(R.string.clipping_note), fontSize = 13.sp, color = Muted)
                }
                "compare" -> {
                    Text(stringResource(R.string.sheet_choose_compare), fontSize = 19.sp)
                    LazyVerticalGrid(GridCells.Adaptive(96.dp), Modifier.heightIn(max = 420.dp).padding(top = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        items(photos.filterNot { it.sha256 == photo.sha256 }, key = { it.sha256 }) { candidate ->
                            LocalThumb(candidate, Modifier.aspectRatio(1f).clip(ButtonShape).clickable {
                                comparison = candidate.sha256
                                sheet = ""
                            })
                        }
                    }
                }
            }
        }
    }
}

internal data class Preview(val frame: Frame?, val loading: Boolean)

@Composable internal fun ZoomPhoto(
    photo: Photo, preview: Preview, grid: Boolean, mask: Bitmap?, modifier: Modifier,
    toggle: () -> Unit, fillScreen: Boolean = false, label: String? = null, swipe: (Int) -> Unit = {}
) {
    val resolver = LocalContext.current.contentResolver
    val click by rememberUpdatedState(toggle)
    val move by rememberUpdatedState(swipe)
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var zoom by remember(photo.sha256, viewport, fillScreen) { mutableFloatStateOf(1f) }
    var pan by remember(photo.sha256, viewport, fillScreen) { mutableStateOf(Offset.Zero) }
    val frame = preview.frame
    if (frame == null) {
        Box(modifier.clickable(onClick = toggle).pointerInput(photo.sha256) {
            var distance = 0f
            detectHorizontalDragGestures(onDragStart = { distance = 0f }, onDragEnd = {
                if (abs(distance) > 54.dp.toPx()) move(if (distance < 0) 1 else -1)
            }) { _, delta -> distance += delta }
        }, contentAlignment = Alignment.Center) {
            if (preview.loading) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
            else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Outlined.HideImage, null, tint = Dim)
                Text(stringResource(R.string.preview_unavailable_title), Modifier.padding(top = 8.dp), color = Muted)
                Text(stringResource(R.string.preview_unavailable_hint), fontSize = 12.sp, color = Muted)
            }
        }
        return
    }
    val widthScale = viewport.width.toFloat() / frame.displayWidth
    val heightScale = viewport.height.toFloat() / frame.displayHeight
    val fit = if (fillScreen) max(widthScale, heightScale).coerceAtLeast(.00001f)
        else min(widthScale, heightScale).coerceIn(.00001f, 1f)
    val nativeZoom = 1f / fit
    val center = Offset(viewport.width / 2f, viewport.height / 2f)
    fun bound(value: Offset, scale: Float): Offset {
        val x = max(0f, (frame.displayWidth * fit * scale - viewport.width)/2)
        val y = max(0f, (frame.displayHeight * fit * scale - viewport.height)/2)
        return Offset(value.x.coerceIn(-x,x), value.y.coerceIn(-y,y))
    }
    val matrix = remember(frame, viewport, fit, zoom, pan) {
        frame.matrix(center.x + pan.x, center.y + pan.y, fit * zoom)
    }
    val tile by produceState<DetailTile?>(null, matrix, photo.sha256) {
        value = null
        if (zoom > 1.01f && fit * zoom >= .55f && frame.bitmap.width < frame.width) {
            delay(135)
            val inverse = Matrix()
            if (matrix.invert(inverse)) {
                val bounds = RectF(0f, 0f, viewport.width.toFloat(), viewport.height.toFloat())
                inverse.mapRect(bounds)
                val region = Rect()
                bounds.roundOut(region)
                if (region.intersect(0, 0, frame.width, frame.height)) {
                    val bitmap = PhotoDecoder.tile(resolver, photo, region)
                    if (bitmap != null) value = DetailTile(region, bitmap)
                }
            }
        }
    }
    val previewDescription = label ?: stringResource(R.string.content_photo_preview)
    Canvas(modifier.onSizeChanged { viewport = it }.clipToBounds()
        .semantics {
            contentDescription = previewDescription
            onClick { click(); true }
            stateDescription = "${(fit * zoom * 100).roundToInt()}%"
        }
        .pointerInput(photo.sha256, viewport, fit) {
            detectTapGestures(
                onTap = { click() },
                onDoubleTap = { point ->
                    if (abs(zoom - 1f) > .01f) { zoom = 1f; pan = Offset.Zero }
                    else {
                        zoom = nativeZoom
                        pan = bound((center - point) * (zoom - 1), zoom)
                    }
                }
            )
        }.pointerInput(photo.sha256, viewport, fit, fillScreen) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                var drag = Offset.Zero
                var pinched = false
                var magnified = zoom > 1.01f
                var panning = false
                do {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.count { it.pressed }
                    if (pressed >= 2) pinched = true
                    val delta = event.calculatePan()
                    drag += delta
                    if (drag.getDistance() > viewConfiguration.touchSlop) panning = true
                    if (pressed > 0 && (pinched || (panning && (zoom > 1f || fillScreen)))) {
                        val previous = zoom
                        val next = (previous * event.calculateZoom()).coerceIn(min(1f, nativeZoom), max(8f, nativeZoom * 4))
                        val focal = event.calculateCentroid(useCurrent = false)
                        if (focal.isSpecified) {
                            pan = bound((pan + center - focal) * (next / previous) + focal - center + delta, next)
                            zoom = next
                            if (next > 1f) magnified = true
                        }
                        if (pinched || delta.getDistance() > 0) event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
                if (!fillScreen && !pinched && !magnified && abs(drag.x) > 54.dp.toPx() && abs(drag.x) > abs(drag.y)*1.5f)
                    move(if (drag.x < 0) 1 else -1)
            }
        }) {
        drawFrame(frame, matrix, tile, mask)
        if (grid) {
            val bounds = RectF(0f, 0f, frame.width.toFloat(), frame.height.toFloat())
            matrix.mapRect(bounds)
            for (i in 1..2) {
                val x = bounds.left + bounds.width() * i / 3
                val y = bounds.top + bounds.height() * i / 3
                drawLine(White.copy(.6f), Offset(x, bounds.top), Offset(x, bounds.bottom), 1.dp.toPx())
                drawLine(White.copy(.6f), Offset(bounds.left, y), Offset(bounds.right, y), 1.dp.toPx())
            }
        }
    }
}

@Composable private fun Histogram(analysis: Analysis, modifier: Modifier) {
    val channels = analysis.channels
    val maximum = channels.maxOf { it.max() }.coerceAtLeast(1)
    val colors = listOf(Color.Red, Color.Green, Color(0xff529bff))
    Canvas(modifier.size(142.dp, 74.dp).background(Color.Black.copy(.72f), RoundedCornerShape(8.dp)).padding(7.dp)) {
        channels.forEachIndexed { channel, values ->
            val width = size.width / 256f
            for (i in values.indices) {
                val height = values[i].toFloat() * size.height / maximum
                drawRect(colors[channel].copy(.78f), Offset(width*i, size.height-height), Size(width+0.3f,height),
                    blendMode = BlendMode.Plus)
            }
        }
    }
}
