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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import studio.fujilink.MainViewModel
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
            Empty(Icons.Outlined.SdCard, "未连接相机", "连接后可浏览相机开放的存储区，\n选择需要导入的原图。",
                Modifier.weight(1f), "前往连接", connect)
            return
        }
        if (stores.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(slot == null, { slot = null }, { Text("全部") })
                stores.forEachIndexed { i, s ->
                    FilterChip(slot == s.id, { slot = s.id }, { Text("存储区 ${i+1}") })
                }
            }
        }
        if (link.phase == Phase.SCANNING) {
            Text("扫描中  ${link.scanned} / ${link.total}", fontSize = 13.sp, color = Muted)
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
        }
        if (showing.isEmpty()) {
            Empty(Icons.Outlined.Collections, "暂无可读照片", when {
                link.phase == Phase.SCANNING -> "正在读取照片目录"
                link.sessionMode == Mode.TETHER -> "联机模式可能只开放新拍摄的照片。\n查看存储卡请使用 USB 读卡器模式。"
                else -> "请检查相机的存储卡或点击刷新"
            }, Modifier.weight(1f))
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${showing.size} 个原图文件", color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton({
                    if (selected.isNotEmpty()) selected.clear()
                    else showing.forEach { if (it.key() !in known) selected[it.key()] = true }
                }) { Text(if (selected.isEmpty()) "选择未导入" else "清空选择") }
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
                                if (on) "已选择" else "选择", Modifier.align(Alignment.TopEnd).padding(6.dp)
                                    .size(20.dp).background(Color.Black.copy(.45f), CircleShape),
                                tint = if (on) Green else White)
                            if (key in known) Label("已导入", Modifier.align(Alignment.BottomStart))
                        }
                        Text(photo.name, color = if (on) Green else White, maxLines = 1, fontSize = 11.sp,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
                        Text(bytes(photo.bytes), color = Muted, fontSize = 11.sp)
                    }
                }
            }
            if (selected.isNotEmpty()) Primary("导入所选  ${selected.size}", Icons.Outlined.Download,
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
                if (favorites) "暂无收藏" else "还没有导入照片",
                if (favorites) "在预览中点按爱心即可收藏" else "校验通过的原图会显示在这里，\n也会保存到手机的 Pictures 目录。",
                Modifier.weight(1f), if (favorites) "查看全部" else "前往连接",
                emptyAction)
            return
        }
        Text("${if (favorites) "已收藏" else "已导入"} ${showing.size} 张", color = Muted, fontSize = 13.sp,
            modifier = Modifier.padding(bottom = 14.dp))
        LazyVerticalGrid(GridCells.Adaptive(104.dp), verticalArrangement = Arrangement.spacedBy(5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp), contentPadding = PaddingValues(bottom = 12.dp)) {
            items(showing, key = { it.sha256 }) { photo ->
                Box(Modifier.aspectRatio(1f).clip(ButtonShape).clickable { open(photo.sha256) }) {
                    LocalThumb(photo, Modifier.fillMaxSize())
                    Label(extension(photo.original), Modifier.align(Alignment.BottomStart))
                    if (photo.favorite) Icon(Icons.Filled.Favorite, "已收藏",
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
    val opts by vm.settings.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        if (tasks.isEmpty() && photos.isEmpty()) {
            Empty(Icons.Outlined.SwapVert, "没有传输任务", "开始导入后，可在这里查看速度和校验结果。",
                Modifier.weight(1f), "查看相机图库", gallery)
            return
        }
        if (paused) Text(if (progress == null) "队列已暂停" else "当前文件完成后暂停", color = Amber, fontSize = 13.sp)
        LazyColumn(contentPadding = PaddingValues(bottom = 15.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (tasks.isNotEmpty()) {
                item { Section("待完成  ·  ${tasks.size}") }
                items(tasks, key = { "t${it.key}" }) { t ->
                    val p = progress?.takeIf { it.key == t.key }
                    val obj = t.remote
                    val state = when {
                        p != null -> p.stage.title + if (p.attempt > 1) " · 第 ${p.attempt} 次" else ""
                        t.error != null -> t.error
                        !link.connected || link.camera?.identity != obj.camera -> "等待原相机重连"
                        paused -> "已暂停"
                        !t.manual && (!opts.auto || opts.rule == Selection.MANUAL) -> "等待启用自动传输"
                        !t.manual && !t.newCapture && opts.rule == Selection.NEW -> "已切换为仅新拍"
                        !t.manual && obj.kind()?.let { !opts.filter.accepts(it) } == true -> "当前格式已排除"
                        else -> "等待传输"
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
                                IconButton({ vm.retry(t) }) { Icon(Icons.Outlined.Refresh, "重试", tint = Green) }
                            if (t.error != null) IconButton({ vm.dismiss(t) }) {
                                Icon(Icons.Outlined.Close, "忽略失败任务", tint = Muted, modifier = Modifier.size(20.dp))
                            }
                        }
                        if (p != null) {
                            Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) {
                                ProgressLine(p)
                                if (p.ratio != null) {
                                    Text("${if (p.bytes == 0L) "0 B" else bytes(p.bytes)} / ${bytes(p.total)}  ·  " +
                                        "${p.ratio?.let { "${(it*100).toInt()}%" } ?: "—"}  ·  ${rate(p.bytesPerSecond)} MB/s" +
                                        (p.secondsLeft?.let { "  ·  约 $it 秒" } ?: ""),
                                        modifier = Modifier.padding(top = 9.dp), color = Muted, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
            if (photos.isNotEmpty()) item { Section("已校验  ·  ${photos.size}") }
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
                        Text("落盘 SHA-256 一致 · ${photo.sourceCheck}",
                            color = if (photo.sourceIncomplete()) Amber else Green, fontSize = 11.sp)
                    }
                    if (photo.sourceIncomplete())
                        Icon(Icons.Outlined.WarningAmber, "源复读未完成", tint = Amber, modifier = Modifier.size(19.dp))
                    else Icon(Icons.Outlined.CheckCircle, "校验完成", tint = Green, modifier = Modifier.size(19.dp))
                }
            }
        }
    }
}
