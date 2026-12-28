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
import studio.fujilink.core.*
import studio.fujilink.preview.Frame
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
    val feed by vm.live.collectAsStateWithLifecycle()
    val latest by vm.received.collectAsStateWithLifecycle()
    val progress by vm.progress.collectAsStateWithLifecycle()
    val paused by vm.paused.collectAsStateWithLifecycle()
    val tether = link.sessionMode == Mode.TETHER
    val ready = link.phase == Phase.READY
    val input = feed.takeIf { ready && tether && progress == null }
    val shot = latest?.takeIf { opts.autoPreview && ready }
    var reviewing by remember(shot) { mutableStateOf(shot != null) }
    LaunchedEffect(shot) {
        if (shot != null) {
            delay((shot.at + 2500 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            reviewing = false
        }
    }
    val picture = if (reviewing) null else input?.let { livePicture(vm, it) }
    val live = picture?.bitmap
    val showLive = live != null
    val photo = shot?.photo?.takeUnless { showLive }
    val resolver = LocalContext.current.contentResolver
    val frame by key(photo?.sha256) {
        produceState<Frame?>(null) { if (photo != null) value = PhotoDecoder.frame(resolver, photo) }
    }
    val issue = when {
        input == null -> null
        input.issue != null -> input.issue
        link.reason != null -> link.reason
        picture != null && picture.at > 0 && live == null ->
            if (SystemClock.elapsedRealtime() >= picture.at + 2500) "取景画面未刷新" else "手机无法解码机身取景画面"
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
            photo != null -> Box(Modifier.fillMaxSize().clickable { preview(photo.sha256) }
                .semantics { if (frame != null) contentDescription = "拍后预览：${photo.original}" },
                contentAlignment = Alignment.Center) {
                frame?.let { FrameImage(it) } ?: Text("原图已保存 · 轻点查看详情", color = Muted)
            }
            showLive -> live?.let {
                Image(it.asImageBitmap(), "X-T5 实时取景",
                    Modifier.fillMaxSize().clickable(onClickLabel = if (controls) "隐藏操作" else "显示操作") {
                        controls = !controls
                    }, contentScale = ContentScale.Fit)
            }
            else -> MonitorStatus(link, issue, progress, paused, opts, vm::connect,
                if (tether) disconnect else vm::disconnect, retry, gallery, vm::mode)
        }
    }
    if (clean) {
        Row(Modifier.align(Alignment.TopStart).padding(10.dp).background(Color.Black.copy(.55f), ButtonShape)
            .padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(Green, CircleShape))
            Text("实时取景", Modifier.padding(start = 6.dp), fontSize = 12.sp, lineHeight = 16.sp)
        }
        val warning = camera != null && (camera.mediaRecord != 1 || camera.priority == 2 ||
            (camera.bufferFree ?: Int.MAX_VALUE) <= 2)
        if (warning || link.transferIssue != null || paused || manual) {
            Column(Modifier.align(Alignment.BottomCenter).padding(8.dp).background(Color.Black.copy(.75f), ButtonShape)
                .padding(horizontal = 12.dp, vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (warning && camera != null) CameraWarning(camera)
                if (link.transferIssue != null) {
                    TextButton(tasks) { Text("${link.transferIssue} · 查看任务", color = Amber, fontSize = 13.sp) }
                } else if (paused || manual) {
                    TextButton(if (paused) vm::pause else gallery) {
                        Text(if (paused) "传输已暂停 · 继续" else "自动传输未开启 · 手动导入")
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
        IconButton(gallery) { Icon(Icons.Outlined.PhotoLibrary, "相机图库", tint = White) }
        menu()
    }
    val anchor = if (split) Modifier.align(Alignment.TopEnd).then(strip).padding(top = 56.dp)
        else Modifier.align(Alignment.TopStart).padding(start = 20.dp)
    Box(anchor.height(52.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.clip(ButtonShape).clickable(onClick = disconnect).padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).background(Green, CircleShape))
            Text(when {
                photo?.sourceIncomplete() == true -> "落盘已校验"
                photo != null -> "原图已校验"
                showLive -> "实时取景"
                tether -> "联机拍摄"
                else -> "读卡导入"
            }, Modifier.padding(start = 7.dp), color = White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Icon(Icons.Outlined.ExpandMore, "断开连接", Modifier.size(18.dp), tint = Muted)
        }
    }
    val panel = if (split) strip.fillMaxHeight().padding(top = 108.dp)
        else strip.heightIn(max = panelHeight).padding(horizontal = 18.dp)
    Column(Modifier.align(Alignment.BottomEnd).then(panel).verticalScroll(rememberScrollState())
        .padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (photo != null) Text(photo.original, fontSize = 13.sp, color = White, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.clickable { preview(photo.sha256) })
        if (photo?.sourceIncomplete() == true)
            Text(photo.sourceCheck, fontSize = 12.sp, color = Amber, textAlign = TextAlign.Center)
        if (tether && camera != null) CameraWarning(camera)
        if (photo != null && issue != null) {
            if (retry != null) TextButton(retry) {
                Text("$issue · 重试取景", color = Amber, fontSize = 12.sp, textAlign = TextAlign.Center)
            } else Text(issue, color = Amber, fontSize = 12.sp, textAlign = TextAlign.Center)
        }
        if (photo != null && !tether) Text("读卡模式无实时取景，监看请改用 USB TETHER 自动拍摄",
            color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center)
        val p = progress
        if (link.transferIssue != null && p == null) {
            TextButton(tasks) {
                Text("${link.transferIssue} · 查看任务", color = Amber, fontSize = 13.sp,
                    lineHeight = 18.sp, textAlign = TextAlign.Center)
            }
        }
        if (p != null) {
            TextButton(tasks) {
                val readings = listOfNotNull(p.ratio?.let { "${(it * 100).toInt()}%" },
                    p.bytesPerSecond?.let { "${rate(it)} MB/s" }).joinToString(" · ")
                val caption = if (photo == null) readings.ifEmpty { "查看任务" }
                    else listOf(p.name, p.stage.title, readings).filter { it.isNotBlank() }.joinToString("\n")
                Text(caption, color = White, fontSize = 13.sp, lineHeight = 19.sp, textAlign = TextAlign.Center)
            }
            ProgressLine(p)
        } else if (paused || manual) {
            TextButton(if (paused) vm::pause else gallery) {
                Text(if (paused) "传输已暂停 · 继续" else "自动传输未开启 · 手动导入", textAlign = TextAlign.Center)
            }
        }
        Text("停拍 → 等校验完成 → 点上方连接状态 → 断开\n等会话关闭再关相机、拔线。直接拔线可能使相机无法关机", color = Dim, fontSize = 11.sp,
            lineHeight = 16.sp, textAlign = TextAlign.Center)
    }
}

@Composable private fun CameraWarning(camera: CameraInfo) {
    val warning = when {
        camera.bufferFree == 0 -> "相机缓存已满，请停止拍摄并核对原图"
        camera.bufferFree != null && camera.bufferFree <= 2 -> "缓存仅余 ${camera.bufferFree}，请暂停拍摄"
        camera.mediaRecord == 4 -> "机身报告未写卡，断开前请核对手机原图"
        camera.mediaRecord == 3 -> "机身报告仅 JPEG 写卡，请核对 RAW"
        camera.mediaRecord == 2 -> "机身报告仅 RAW 写卡，请核对 JPEG"
        camera.mediaRecord == 1 -> "机身报告 RAW + JPEG 写卡，请先试拍验卡"
        else -> "机身写卡状态未知，请先试拍验卡"
    }
    Text(warning + if (camera.priority == 2) "\nUSB 优先，机身快门可能不可用" else "",
        color = Amber, fontSize = 12.sp, lineHeight = 18.sp, textAlign = TextAlign.Center)
}

@Composable internal fun MonitorStatus(
    link: LinkState, issue: String?, progress: Progress?, paused: Boolean, opts: Options,
    connect: () -> Unit, cancel: () -> Unit, retryLive: (() -> Unit)?, gallery: () -> Unit,
    switchMode: (Mode) -> Unit,
) {
    val problem = link.phase == Phase.ERROR || issue != null
    val reading = link.sessionMode == Mode.READER
    val title = when (link.phase) {
        Phase.IDLE -> "未连接"
        Phase.PERMISSION -> "等待 USB 授权"
        Phase.CONFIRM -> "等待联机确认"
        Phase.OPENING -> "正在连接相机"
        Phase.CLOSING -> "正在断开"
        Phase.RECONNECTING -> link.message
        Phase.SCANNING -> "正在读取相机目录"
        Phase.ERROR -> "连接异常"
        Phase.READY -> when {
            progress != null -> progress.stage.title
            reading -> "已连接 · 读卡模式"
            issue != null -> if (link.liveSupported) "取景中断" else "实时取景不可用"
            link.liveSupported -> "正在获取取景画面"
            else -> "等待机身快门"
        }
    }
    val detail = when (link.phase) {
        Phase.IDLE -> link.message.ifBlank { "请用 USB-C 数据线连接 X-T5 并开机" }
        Phase.PERMISSION -> "请在系统提示中允许 Fujilink 访问相机"
        Phase.CONFIRM -> "请检查机身是否已选择 USB TETHER 自动拍摄"
        Phase.OPENING -> "正在建立 USB 会话"
        Phase.CLOSING -> if (progress == null) link.message else "${progress.stage.title} · 正在处理当前文件，请勿拔线"
        Phase.RECONNECTING -> link.reason ?: "USB 通信中断，请检查数据线与相机电源"
        Phase.SCANNING -> if (link.total > 0) "${link.scanned} / ${link.total}" else "请稍候，暂时不要拍摄"
        Phase.ERROR -> link.message.ifBlank { "请检查 USB 通信设置、OTG 和数据线" }
        Phase.READY -> when {
            progress != null -> progress.name
            reading -> "读卡模式没有实时取景。\n监看请安全断开，机身改选 USB TETHER 自动拍摄。"
            issue != null -> "$issue\n" + when {
                paused -> "照片传输已暂停"
                !opts.auto || opts.rule == Selection.MANUAL -> "可在相机图库手动导入"
                else -> "仍可接收拍后原图"
            }
            link.liveSupported -> "请退出相机菜单或回放"
            paused -> "照片传输已暂停"
            !opts.auto || opts.rule == Selection.MANUAL -> "实时取景未启用，照片需手动导入"
            !opts.autoPreview -> "实时取景未启用，拍后可在本地相册查看"
            else -> "未启用实时取景，照片校验完成后会自动显示"
        }
    }
    val idle = link.phase == Phase.IDLE && link.message.isBlank()
    val detect = if (idle) Modifier.clickable(onClickLabel = "重新检测", onClick = connect) else Modifier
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
                    Text(if (problem) "重新连接" else "重新检测", Modifier.padding(start = 6.dp))
                }
                link.suggestedMode?.let { mode ->
                    TextButton({ switchMode(mode) }) { Text("切换到${mode.title}") }
                }
            }
            link.busy && !link.connected && link.phase != Phase.CLOSING -> TextButton(cancel) { Text("取消连接") }
            issue != null && retryLive != null -> TextButton(retryLive) { Text("重试取景") }
            reading && link.connected && progress == null -> TextButton(gallery) { Text("查看相机图库") }
        }
    }
}
