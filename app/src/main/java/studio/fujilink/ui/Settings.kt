package studio.fujilink.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import studio.fujilink.MainViewModel
import studio.fujilink.core.*

@Composable private fun Item(name: String, value: String = "", action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).clickable(onClick = action)
        .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(name, fontSize = 15.sp)
        Spacer(Modifier.width(8.dp))
        Text(value, color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f), textAlign = TextAlign.End,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Outlined.ChevronRight, null, Modifier.padding(start = 5.dp).size(18.dp), tint = Dim)
    }
}

@Composable private fun Rule() = HorizontalDivider(Modifier.padding(start = 16.dp), thickness = .5.dp, color = Divider)

@Composable internal fun SettingsPage(vm: MainViewModel, opts: Options, link: LinkState, guide: () -> Unit, debug: () -> Unit) {
    var editing by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        TwoColumns({
            Section("传输  ·  ${opts.mode.title}")
            PanelBox {
                Item("导入范围", opts.rule.title) { editing = "range" }
                Rule()
                Item("自动传输格式", opts.filter.title) { editing = "filter" }
                Rule()
                Item("保存目录", "Pictures/${opts.folder}/") { editing = "path" }
            }
            Section("完成后")
            PanelBox {
                SwitchRow("全屏预览最新照片", opts.autoPreview) { b -> vm.edit { it.copy(autoPreview = b) } }
                Rule()
                SwitchRow("振动提示", opts.vibrate) { b -> vm.edit { it.copy(vibrate = b) } }
                Rule()
                NotificationSettings()
            }
        }, {
            Section("完整性与兼容性")
            PanelBox {
                SwitchRow("额外复读相机源文件", opts.readBackSource, detail = "关闭后仍校验传输流和落盘 SHA-256。") { b ->
                    vm.edit { it.copy(readBackSource = b) }
                }
                Rule()
                SwitchRow("兼容 PTP", opts.forcePtp, enabled = !link.connected && !link.busy,
                    detail = "读取异常时断开后启用。使用同步 PTP，关闭 X-T5 源复读预读。") { b ->
                    vm.edit { it.copy(forcePtp = b) }
                }
            }
            Section("帮助")
            PanelBox {
                Item("X-T5 连接指南", action = guide)
                Rule()
                Item("USB 诊断", action = debug)
            }
        })
        Text("Fujilink 1.1.4  ·  仅本地存储  ·  无网络权限",
            Modifier.fillMaxWidth().padding(top = 22.dp), color = Dim, fontSize = 12.sp, textAlign = TextAlign.Center)
    }
    if (editing == "path") {
        var path by remember { mutableStateOf(opts.folder) }
        AlertDialog(onDismissRequest = { editing = "" }, title = { Text("保存目录") },
            text = {
                Column {
                    Text("Pictures 文件夹下的子目录，按拍摄日期自动分组。", color = Muted)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(path, { path = it }, singleLine = true, label = { Text("相对目录") },
                        isError = !validFolder(path), supportingText = { Text(if (validFolder(path))
                            "Pictures/$path/年-月-日/" else "请使用有效的文件夹名称，可用 / 分隔") })
                }
            },
            confirmButton = { TextButton({ vm.edit { it.copy(folder = path) }; editing = "" }, enabled = validFolder(path)) { Text("保存") } },
            dismissButton = { TextButton({ editing = "" }) { Text("取消") } })
    }
    if (editing == "range" || editing == "filter") {
        val range = editing == "range"
        val choices = if (range) Selection.entries.map { it.title } else Filter.entries.map { it.title }
        AlertDialog(onDismissRequest = { editing = "" }, title = { Text(if (range) "导入范围" else "自动传输格式") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    choices.forEachIndexed { i, text ->
                        Row(Modifier.fillMaxWidth().clickable {
                            vm.edit { if (range) it.withRule(Selection.entries[i]).copy(auto = Selection.entries[i] != Selection.MANUAL)
                                else it.copy(filter = Filter.entries[i]) }
                            editing = ""
                        }.padding(vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton((if (range) opts.rule.ordinal else opts.filter.ordinal) == i, null)
                            Spacer(Modifier.width(12.dp))
                            Text(text)
                        }
                    }
                    Text(when {
                        !range -> "手动勾选可导入其他格式。"
                        opts.mode == Mode.READER -> "读卡时相机可能无法拍摄。选「仅连接后新拍」会跳过连接时已有的文件。"
                        else -> "联机模式的存储区可能仅保留本次拍摄的文件。"
                    }, color = Muted, fontSize = 13.sp)
                }
            }, confirmButton = { TextButton({ editing = "" }) { Text("关闭") } })
    }
}

@Composable private fun NotificationSettings() {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(NotificationManager::class.java) }
    var enabled by remember { mutableStateOf(manager.areNotificationsEnabled()) }
    var requested by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        enabled = manager.areNotificationsEnabled()
        requested = true
    }
    LifecycleResumeEffect(manager) {
        enabled = manager.areNotificationsEnabled()
        onPauseOrDispose { }
    }
    Item("传输通知", if (enabled) "已开启" else "未开启") {
        if (Build.VERSION.SDK_INT >= 33 && !requested &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            request.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }
    }
}

@Composable private fun SubTitle(title: String, back: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp)) {
        IconButton(back, Modifier.align(Alignment.CenterStart)) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回") }
        Text(title, Modifier.align(Alignment.Center), fontWeight = FontWeight.Medium, fontSize = 17.sp,
            letterSpacing = .5.sp)
    }
    HorizontalDivider(color = Divider, thickness = .5.dp)
}

@Composable internal fun Guide(back: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        SubTitle("X-T5 连接指南", back)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 500.dp
            val artWidth = if (maxWidth < 640.dp) .28f else .35f
            Row(Modifier.fillMaxSize().padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (wide) ConnectionArt(Modifier.fillMaxWidth(artWidth).fillMaxHeight().padding(bottom = 28.dp))
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 30.dp)) {
                    if (!wide) ConnectionArt(Modifier.fillMaxWidth().height(155.dp))
                    GuideStep("01", "准备手机和数据线", "相机无需安装软件或刷机。手机开启 OTG，用 1 米内的 USB-C 数据线直连。")
                    GuideStep("02", "启用 USB 通信", "机身「网络/USB 设置 → USB 电源/通讯设置」选「自动」或「电源关/通信开」。")
                    GuideStep("03", "选择机身连接模式", "监看和即拍即传：机身选「USB TETHER 自动拍摄」（AUTO）。关机插线再开机。打开 Fujilink 即自动检测，允许 USB 访问并确认写卡风险。不要用固定模式。\n\n导入已有照片：相机选「USB 读卡器」，应用在右上角「⋯ → 连接与传输」选「读卡导入」。开机后插线。读卡时无实时取景，可能不能拍摄。")
                    Text("联机可能不写卡。请先试拍，核对手机原图和存储卡。X-T5 联机效果仍待实机验证。", Modifier.padding(vertical = 12.dp), color = Amber, fontSize = 14.sp, lineHeight = 22.sp)
                    GuideStep("04", "查看画面", "默认只读取景。需要连续刷新时，在联机确认框勾选「连续取景：允许清除本次临时预览」。轻点画面显示或收起操作区。传输原图时取景暂停，轻点拍后照片可放大。若提示源复读未完成，请核对手机与实卡原件。")
                    GuideStep("05", "安全断开", "先停拍，等所有原图校验完成。轻点操作区连接状态，点「断开」。等「会话已关闭」并确认机身退出联机，再关相机，最后拔线。直接拔线可能使机身无法关机。")
                }
            }
        }
    }
}

@Composable private fun GuideStep(n: String, title: String, text: String) {
    Column {
        Row(Modifier.padding(vertical = 16.dp)) {
            Text(n, fontFamily = FontFamily.Monospace, color = Green, fontSize = 16.sp)
            Column(Modifier.padding(start = 15.dp)) {
                Text(title, fontWeight = FontWeight.Medium, fontSize = 16.sp)
                Text(text, Modifier.padding(top = 7.dp), fontSize = 14.sp, color = Muted, lineHeight = 22.sp)
            }
        }
        HorizontalDivider(color = Divider, thickness = .5.dp)
    }
}

@Composable internal fun DiagnosticsPage(vm: MainViewModel, state: LinkState, back: () -> Unit) {
    val usb by vm.diagnostics.usb.collectAsStateWithLifecycle()
    val events by vm.diagnostics.log.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) vm.export(uri)
    }
    Column(Modifier.fillMaxSize()) {
        SubTitle("USB 诊断", back)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)
            .padding(bottom = 30.dp)) {
            if (state.message.isNotEmpty()) Text(state.message, color = if (state.phase == Phase.ERROR) Error else Muted)
            DiagnosticBlock("USB 设备", usb)
            DiagnosticBlock("PTP / MTP 能力", vm.diagnostics.capability(state.camera))
            Section("日志导出")
            Primary("导出脱敏日志", Icons.Outlined.FileDownload, Modifier.fillMaxWidth()) {
                picker.launch("Fujilink-USB.txt")
            }
            Text("请保存至手机本地。日志排除设备路径、序列号、存储卷名、照片名、摘要及 EXIF。",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 9.dp))
            DiagnosticBlock("近期通信", events.joinToString("\n").ifEmpty { "暂无通信记录" })
        }
    }
}

@Composable private fun DiagnosticBlock(title: String, value: String) {
    Section(title)
    PanelBox {
        SelectionContainer {
            Text(value, Modifier.padding(16.dp), fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 19.sp)
        }
    }
}
