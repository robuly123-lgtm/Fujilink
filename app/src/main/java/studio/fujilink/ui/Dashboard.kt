package studio.fujilink.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import studio.fujilink.MainViewModel
import studio.fujilink.core.*
import studio.fujilink.data.Photo
import studio.fujilink.preview.Frame
import studio.fujilink.preview.PhotoDecoder

@Composable internal fun Dashboard(
    vm: MainViewModel, link: LinkState, opts: Options, latest: Photo?, guide: () -> Unit,
    disconnect: () -> Unit, preview: (String) -> Unit, tasks: () -> Unit
) {
    val p by vm.progress.collectAsStateWithLifecycle()
    val today by vm.today.collectAsStateWithLifecycle()
    val paused by vm.paused.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
        TwoColumns({
            ConnectionPanel(vm, link, opts, guide, disconnect)
        }, {
            TransferPanel(vm, p, today, paused, opts, tasks)
            if (latest != null) LatestPhoto(latest) { preview(latest.sha256) }
        })
    }
}

@Composable private fun ConnectionPanel(
    vm: MainViewModel, link: LinkState, opts: Options, guide: () -> Unit, disconnect: () -> Unit,
) {
    val blocked = link.phase == Phase.ERROR
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth().clip(ButtonShape).background(Panel).padding(4.dp)) {
            Mode.entries.forEach { mode ->
                val on = mode == opts.mode
                val fill by animateColorAsState(if (on) Color(0xff303333) else Color.Transparent, label = "工作模式")
                Row(Modifier.weight(1f).height(42.dp).clip(ButtonShape).background(fill)
                    .selectable(on, role = Role.Tab, onClick = { vm.mode(mode) }),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (mode == Mode.READER) Icons.Outlined.SdCard else Icons.Outlined.PhotoCamera,
                        null, Modifier.size(18.dp), tint = if (on) Green else Muted)
                    Spacer(Modifier.width(8.dp))
                    Text(mode.title, color = if (on) White else Muted, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                }
            }
        }
        if (link.connected) {
            CameraStatus(link, disconnect)
            PanelBox {
                Empty(Icons.Outlined.PhotoCamera, if (link.phase == Phase.SCANNING) "正在读取目录" else link.message,
                    if (opts.mode == Mode.TETHER) "用相机实体快门拍摄，先检查写卡状态" else "可在相机图库中选择照片")
                if (link.phase == Phase.SCANNING) {
                    if (link.total > 0) LinearProgressIndicator({ link.scanned.toFloat() / link.total }, Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        } else {
            PanelBox {
                Column(Modifier.fillMaxWidth().padding(start = 17.dp, end = 17.dp, top = 12.dp, bottom = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(when {
                        link.busy -> link.message
                        blocked -> "连接未完成"
                        else -> "连接相机"
                    }, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(7.dp))
                    Text(if (link.phase == Phase.CLOSING) "请等待会话关闭后再关相机" else if (blocked) link.message else if (opts.mode == Mode.TETHER)
                        "机身选择 USB TETHER 自动拍摄，连接前确认写卡风险"
                    else "在 X-T5 上选择 USB 读卡器，用 USB-C 线连接手机",
                        fontSize = 13.sp, color = if (blocked || opts.mode == Mode.TETHER) Amber else Muted,
                        textAlign = TextAlign.Center, lineHeight = 20.sp)
                    Spacer(Modifier.height(8.dp))
                    if (link.busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (link.phase != Phase.CLOSING) TextButton(vm::disconnect) { Text("取消连接") }
                    } else {
                        Primary(if (blocked) "重新连接" else "检测相机", Icons.Outlined.Usb,
                            Modifier.fillMaxWidth(), click = vm::connect)
                    }
                    TextButton(guide, contentPadding = PaddingValues(horizontal = 14.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.MenuBook, null, Modifier.size(16.dp), tint = Muted)
                        Spacer(Modifier.width(6.dp))
                        Text("X-T5 连接指南", color = Muted, fontSize = 13.sp)
                        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(17.dp), tint = Muted)
                    }
                }
            }
        }
    }
}

@Composable private fun TransferPanel(
    vm: MainViewModel, p: Progress?, today: Int, paused: Boolean, opts: Options, tasks: () -> Unit,
) {
    Column(Modifier.padding(bottom = 12.dp)) {
        PanelBox {
            Row(Modifier.fillMaxWidth().clickable(onClick = tasks).padding(horizontal = 20.dp, vertical = 17.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Metric("实时速度", rate(p?.bytesPerSecond), "MB/s", Modifier.weight(1f))
                Box(Modifier.height(36.dp).width(1.dp).background(Divider))
                Metric("今日已传输", today.toString(), "张", Modifier.weight(1f).padding(start = 24.dp))
                Icon(Icons.Outlined.ChevronRight, "查看传输任务", tint = Dim, modifier = Modifier.size(19.dp))
            }
            if (p != null) {
                val progress = p
                Row(Modifier.padding(horizontal = 18.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(progress.name, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(progress.stage.title, fontSize = 12.sp, color = Green)
                }
                ProgressLine(progress, Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
            }
            HorizontalDivider(Modifier.padding(horizontal = 17.dp), color = Divider)
            SwitchRow("自动传输", opts.auto && opts.rule != Selection.MANUAL, Icons.Outlined.Bolt,
                if (paused) "队列已暂停，前往传输任务继续" else "${opts.rule.title}  ·  ${opts.filter.title}") { enabled ->
                vm.edit {
                    if (enabled && it.rule == Selection.MANUAL) it.copy(auto = true)
                        .withRule(if (it.mode == Mode.TETHER) Selection.NEW else Selection.UNSEEN)
                    else it.copy(auto = enabled)
                }
            }
        }
    }
}

@Composable private fun CameraStatus(link: LinkState, disconnect: () -> Unit) {
    val camera = link.camera ?: return
    PanelBox {
        Row(Modifier.padding(start = 17.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(camera.model, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                val status = buildList {
                    camera.battery?.let { add("电量 $it%") }
                    camera.readableStores().filterNot { it.volatile }.forEachIndexed { i, s ->
                        s.free?.let { add("存储 ${i+1} 剩余 ${if (it == 0L) "0 B" else bytes(it)}") }
                    }
                    if (isEmpty()) add(camera.protocol)
                }
                Text(status.joinToString("  ·  "), color = Muted, fontSize = 12.sp)
            }
            TextButton(disconnect) { Text("断开", color = Muted) }
        }
        if (link.sessionMode == Mode.TETHER) {
            val status = when (camera.mediaRecord) {
                1 -> "机身报告 RAW + JPEG 写卡，请先试拍验卡"
                2 -> "机身报告仅 RAW 写卡，请检查双格式"
                3 -> "机身报告仅 JPEG 写卡，RAW 可能丢失"
                4 -> "机身报告未写卡，断开可能丢失原图"
                else -> "无法确认机身写卡，请用非重要照片试拍"
            }
            Text(status + (camera.bufferFree?.let { " · 缓存余 $it" } ?: "") +
                (if (camera.priority == 2) "\n当前为 USB 优先，实体快门可能不可用" else ""),
                color = Amber, fontSize = 12.sp, lineHeight = 17.sp,
                modifier = Modifier.padding(start = 17.dp, end = 17.dp, bottom = 12.dp))
        }
    }
}

@Composable private fun Metric(name: String, value: String, unit: String, modifier: Modifier) {
    Column(modifier) {
        Text(name, color = Muted, fontSize = 12.sp)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, fontSize = 24.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            Text(unit, fontSize = 12.sp, color = Muted, modifier = Modifier.padding(start = 6.dp, bottom = 4.dp))
        }
    }
}

@Composable private fun LatestPhoto(photo: Photo, open: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val image by produceState<Frame?>(null, photo.sha256) {
        value = null
        value = PhotoDecoder.frame(resolver, photo)
    }
    Box(Modifier.fillMaxWidth().aspectRatio(1.5f).clip(CardShape).background(Panel).clickable(onClick = open),
        contentAlignment = Alignment.Center) {
        val frame = image
        if (frame == null) Icon(Icons.Outlined.Image, null, tint = Dim)
        else FrameImage(frame)
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(.82f))))
            .padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(photo.original, fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.Fullscreen, "全屏预览", Modifier.size(22.dp))
        }
    }
}
