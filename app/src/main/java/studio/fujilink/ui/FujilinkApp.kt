package studio.fujilink.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import studio.fujilink.MainViewModel
import studio.fujilink.core.*

private enum class Tab(val title: String) {
    MONITOR("监看"), HOME("连接与传输"), CAMERA("相机图库"),
    QUEUE("传输任务"), LOCAL("本地相册"), SETTINGS("软件设置")
}

@Composable internal fun FujilinkApp(vm: MainViewModel) {
    MaterialTheme(colorScheme = Scheme, shapes = CameraShapes) {
        val link by vm.link.collectAsStateWithLifecycle()
        val settings by vm.settings.collectAsStateWithLifecycle()
        val newest by vm.newest.collectAsStateWithLifecycle()
        val count by vm.count.collectAsStateWithLifecycle()
        val latest by vm.latest.collectAsStateWithLifecycle()
        val notice by vm.notice.collectAsStateWithLifecycle()
        val launch by vm.monitorLaunch.collectAsStateWithLifecycle()
        var tab by rememberSaveable(launch) { mutableStateOf(Tab.MONITOR) }
        var favorites by rememberSaveable(tab) { mutableStateOf(false) }
        var sub by rememberSaveable(launch) { mutableStateOf("") }
        var viewing by rememberSaveable(launch) { mutableStateOf<String?>(null) }
        var disconnect by rememberSaveable(launch) { mutableStateOf(false) }
        val snack = remember { SnackbarHostState() }
        LaunchedEffect(link.connected) {
            if (!link.connected) {
                if (tab == Tab.MONITOR) viewing = null
                disconnect = false
            }
        }
        LaunchedEffect(notice) {
            val message = notice ?: return@LaunchedEffect
            snack.showSnackbar(message, duration = SnackbarDuration.Short)
            vm.acknowledge(message)
        }
        LaunchedEffect(latest, newest?.sha256) {
            val hash = latest ?: return@LaunchedEffect
            if (newest?.sha256 == hash) {
                // Let users inspect the queue or adjust settings during a burst.
                if (settings.autoPreview && link.connected && tab == Tab.HOME && sub.isEmpty()) viewing = hash
                vm.viewed(hash)
            }
        }
        BackHandler(enabled = viewing == null && (sub.isNotEmpty() || tab != Tab.MONITOR)) {
            if (sub.isNotEmpty()) sub = "" else tab = Tab.MONITOR
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (viewing != null) {
                val photos by vm.photos.collectAsStateWithLifecycle()
                val hash = viewing!!
                val available = if (photos.any { it.sha256 == hash }) photos else listOfNotNull(newest)
                if (available.isNotEmpty()) {
                    PhotoViewer(vm, available, hash, { viewing = it }) { viewing = null }
                } else {
                    BackHandler { viewing = null }
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
            } else if (tab == Tab.MONITOR && sub.isEmpty()) {
                MonitorScreen(vm, link, settings, { disconnect = true },
                    { viewing = it }, { tab = Tab.CAMERA }, { tab = Tab.QUEUE }) {
                    MoreTools(tab, count, guide = { sub = "guide" }) { tab = it }
                }
            } else {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    if (sub.isNotEmpty()) {
                        if (sub == "guide") Guide { sub = "" }
                        else DiagnosticsPage(vm, link) { sub = "" }
                    } else {
                        Box(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp)) {
                            TextButton({ tab = Tab.MONITOR }, Modifier.align(Alignment.CenterStart),
                                colors = ButtonDefaults.textButtonColors(contentColor = White)) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(19.dp))
                                Text("返回监看", Modifier.padding(start = 6.dp), fontSize = 14.sp)
                            }
                            Text(tab.title, Modifier.align(Alignment.Center), fontSize = 17.sp,
                                letterSpacing = .5.sp, fontWeight = FontWeight.Medium)
                            Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
                                when (tab) {
                                    Tab.CAMERA -> if (link.connected) IconButton(vm::refresh) {
                                        Icon(Icons.Outlined.Refresh, "重新扫描")
                                    }
                                    Tab.LOCAL -> IconToggleButton(favorites, { favorites = it }) {
                                        Icon(if (favorites) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                                            "仅收藏", tint = if (favorites) Green else White)
                                    }
                                    Tab.QUEUE -> {
                                        val paused by vm.paused.collectAsStateWithLifecycle()
                                        if (count > 0 || paused) TextButton(vm::pause) {
                                            Text(if (paused) "继续" else "暂停")
                                        }
                                    }
                                    else -> Unit
                                }
                                MoreTools(tab, count) { tab = it }
                            }
                        }
                        HorizontalDivider(thickness = .5.dp, color = Divider)
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.widthIn(max = 840.dp).fillMaxSize().padding(horizontal = 18.dp)) {
                                when (tab) {
                                        Tab.MONITOR -> Unit
                                        Tab.HOME -> Dashboard(vm, link, settings, newest,
                                            guide = { sub = "guide" }, disconnect = { disconnect = true },
                                            preview = { viewing = it }, tasks = { tab = Tab.QUEUE })
                                        Tab.CAMERA -> CameraGallery(vm, link, { tab = Tab.MONITOR }, { tab = Tab.QUEUE })
                                        Tab.QUEUE -> QueuePage(vm, link, vm.tasks.collectAsStateWithLifecycle().value,
                                            vm.photos.collectAsStateWithLifecycle().value, { viewing = it }, { tab = Tab.CAMERA })
                                        Tab.LOCAL -> Album(vm.photos.collectAsStateWithLifecycle().value, favorites,
                                            { viewing = it }) { if (favorites) favorites = false else tab = Tab.MONITOR }
                                        Tab.SETTINGS -> SettingsPage(vm, settings, link,
                                            { sub = "guide" }, { sub = "debug" })
                                }
                            }
                        }
                    }
                }
            }
            SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 60.dp)) {
                Snackbar(it, containerColor = Raised, contentColor = White, shape = ButtonShape)
            }
        }
        if (link.phase == Phase.CONFIRM) key(link.usbName) { RiskDialog(vm) }
        if (disconnect) {
            AlertDialog(onDismissRequest = { disconnect = false }, title = { Text("断开 USB 会话？") },
                text = { Text(if (link.sessionMode == Mode.TETHER)
                    "请先停止拍摄，核对已保存的原图。断开后机身缓存可能丢失。等应用提示会话已关闭，再关相机、拔线。直接拔线可能使相机无法关机。"
                    else "应用会等待当前文件处理结束，保留未完成的队列。等会话关闭后再关相机、拔线。") },
                confirmButton = { TextButton({ disconnect = false; vm.disconnect() }) { Text("断开", color = Error) } },
                dismissButton = { TextButton({ disconnect = false }) { Text("取消") } })
        }
    }
}

@Composable private fun MoreTools(current: Tab, count: Int, guide: (() -> Unit)? = null, select: (Tab) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val window = LocalWindowInfo.current.containerSize
    val columns = with(LocalDensity.current) {
        if (window.height.toDp() < 370.dp && window.width.toDp() >= 440.dp) 2 else 1
    }
    Box {
        IconButton({ expanded = true }) {
            Icon(Icons.Outlined.MoreHoriz, "更多功能", tint = White)
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = Panel, shape = ButtonShape) {
            val choices = buildList<Tab?> {
                if (guide != null) add(null)
                addAll(Tab.entries.filter { it != current && it != Tab.MONITOR })
            }
            choices.chunked(columns).forEachIndexed { i, row ->
                if (i > 0 && (columns == 2 || row.first() == Tab.SETTINGS || (guide != null && i == 1))) {
                    HorizontalDivider(color = Divider, thickness = .5.dp)
                }
                Row {
                    row.forEachIndexed { index, item ->
                        if (index > 0) VerticalDivider(Modifier.height(32.dp).align(Alignment.CenterVertically),
                            color = Divider, thickness = .5.dp)
                        DropdownMenuItem(
                            modifier = Modifier.width(156.dp),
                            text = { Text(item?.title ?: "X-T5 连接指南", fontSize = 15.sp, fontWeight = FontWeight.Normal) },
                            trailingIcon = if (item == Tab.QUEUE && count > 0) {
                                { Text(if (count > 999) "999+" else "$count", color = Green) }
                            } else null,
                            onClick = {
                                expanded = false
                                if (item == null) guide?.invoke() else select(item)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable private fun RiskDialog(vm: MainViewModel) {
    var agreed by remember { mutableStateOf(false) }
    var mirror by remember { mutableStateOf(false) }
    var priority by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var monitor by remember { mutableStateOf(true) }
    var previewCleanup by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = vm::disconnect, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(horizontal = 18.dp, vertical = 8.dp).widthIn(max = 640.dp).fillMaxWidth(),
            color = Panel, shape = CardShape) {
            Column(Modifier.padding(horizontal = 22.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.WarningAmber, null, tint = Amber)
                    Text("联机可能不写卡", Modifier.padding(start = 9.dp), fontSize = 19.sp, fontWeight = FontWeight.Medium)
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 8.dp)) {
                    Text("机身请选择 USB TETHER 自动拍摄（AUTO），勿用固定模式。照片仅存于缓存时，断线、关机或缓存满会丢片。",
                        color = White, fontSize = 15.sp, lineHeight = 21.sp)
                    Text("默认只读取景并接收原图。先试拍并核对存储卡。",
                        Modifier.padding(top = 6.dp), color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
                    if (monitor) {
                        CheckLine("连续取景：允许清除本次临时预览", previewCleanup) { previewCleanup = it; agreed = false }
                        Text("仅清除 X-T5 取景区的 0x80000001，不删除原图。未勾选时部分机身只返回首帧。",
                            color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    TextButton({ advanced = !advanced }, contentPadding = PaddingValues(0.dp)) {
                        Text(if (advanced) "收起 X-T5 选项" else "X-T5 取景与写卡选项")
                        Icon(if (advanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                    }
                    if (advanced || mirror || priority || !monitor) {
                        CheckLine("请求实时取景", monitor) { monitor = it; previewCleanup = false; agreed = false }
                        Text("以下两项会修改机身连接设置，可能保留到下次开机，仍须验卡。", fontSize = 12.sp, color = Amber)
                        CheckLine("请求机身同时记录 RAW + JPEG", mirror) { mirror = it; agreed = false }
                        CheckLine("请求机身优先，保留实体快门", priority) { priority = it; agreed = false }
                    }
                    if (mirror || priority) CheckLine("我已选择 AUTO 并确认修改设置", agreed) { agreed = it }
                }
                Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(vm::disconnect) { Text("取消") }
                    Button({ vm.confirm(mirror, priority, monitor, previewCleanup) }, enabled = (!mirror && !priority) || agreed,
                        shape = ButtonShape, colors = ButtonDefaults.buttonColors(containerColor = White, contentColor = Ink)) {
                        Text(if (mirror || priority) "应用请求并连接" else if (monitor) "已选 AUTO，开始监看" else "已选 AUTO，仅收照片")
                    }
                }
            }
        }
    }
}

@Composable private fun CheckLine(text: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null)
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 13.sp, lineHeight = 19.sp)
    }
}
