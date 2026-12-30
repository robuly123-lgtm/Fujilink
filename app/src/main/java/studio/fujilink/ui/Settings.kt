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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import studio.fujilink.MainViewModel
import studio.fujilink.R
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
    val instant = opts.mode == Mode.TETHER && !opts.useViewfinder
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        TwoColumns({
            Section(stringResource(R.string.settings_section_viewfinder))
            PanelBox {
                SwitchRow(stringResource(R.string.settings_use_viewfinder), opts.useViewfinder,
                    enabled = !link.connected && !link.busy,
                    detail = stringResource(if (opts.useViewfinder) R.string.settings_use_viewfinder_detail
                        else R.string.settings_viewfinder_disabled_detail)) { b -> vm.edit { it.copy(useViewfinder = b) } }
            }
            Section(stringResource(R.string.settings_section_transfer, stringResource(opts.mode.titleRes)))
            PanelBox {
                if (instant || link.verifiedTransfer) {
                    Text(stringResource(if (link.verifiedTransfer) R.string.verified_transfer_rules
                        else R.string.instant_transfer_rules), Modifier.padding(16.dp),
                        color = Green, fontSize = 13.sp, lineHeight = 18.sp)
                } else {
                    Item(stringResource(R.string.settings_import_range), stringResource(opts.rule.titleRes)) { editing = "range" }
                    Rule()
                    Item(stringResource(R.string.settings_auto_formats), stringResource(opts.filter.titleRes)) { editing = "filter" }
                }
                Rule()
                Item(stringResource(R.string.settings_save_folder), "Pictures/${opts.folder}/") { editing = "path" }
            }
            Section(stringResource(R.string.settings_section_after))
            PanelBox {
                SwitchRow(stringResource(R.string.settings_auto_preview), instant || opts.autoPreview, enabled = !instant) { b ->
                    vm.edit { it.copy(autoPreview = b) }
                }
                Rule()
                SwitchRow(stringResource(R.string.settings_vibrate), opts.vibrate) { b -> vm.edit { it.copy(vibrate = b) } }
                Rule()
                NotificationSettings()
            }
        }, {
            Section(stringResource(R.string.settings_section_integrity))
            PanelBox {
                SwitchRow(stringResource(R.string.settings_readback_source), opts.readBackSource,
                    enabled = !link.verifiedTransfer,
                    detail = stringResource(R.string.settings_readback_source_detail)) { b ->
                    vm.edit { it.copy(readBackSource = b) }
                }
                Rule()
                SwitchRow(stringResource(R.string.settings_compatible_ptp), opts.forcePtp, enabled = !link.connected && !link.busy,
                    detail = stringResource(R.string.settings_compatible_ptp_detail)) { b ->
                    vm.edit { it.copy(forcePtp = b) }
                }
            }
            Section(stringResource(R.string.settings_section_help))
            PanelBox {
                Item(stringResource(R.string.xt5_connection_guide), action = guide)
                Rule()
                Item(stringResource(R.string.settings_usb_diagnostics), action = debug)
            }
        })
        Text(stringResource(R.string.settings_footer),
            Modifier.fillMaxWidth().padding(top = 22.dp), color = Dim, fontSize = 12.sp, textAlign = TextAlign.Center)
    }
    if (editing == "path") {
        var path by remember { mutableStateOf(opts.folder) }
        AlertDialog(onDismissRequest = { editing = "" }, title = { Text(stringResource(R.string.settings_folder_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.settings_folder_help), color = Muted)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(path, { path = it }, singleLine = true,
                        label = { Text(stringResource(R.string.settings_relative_folder)) },
                        isError = !validFolder(path), supportingText = { Text(if (validFolder(path))
                            stringResource(R.string.settings_folder_preview, path) else stringResource(R.string.settings_folder_invalid)) })
                }
            },
            confirmButton = { TextButton({ vm.edit { it.copy(folder = path) }; editing = "" }, enabled = validFolder(path)) {
                Text(stringResource(R.string.action_save)) } },
            dismissButton = { TextButton({ editing = "" }) { Text(stringResource(R.string.action_cancel)) } })
    }
    if (editing == "range" || editing == "filter") {
        val range = editing == "range"
        AlertDialog(onDismissRequest = { editing = "" },
            title = { Text(stringResource(if (range) R.string.settings_import_range_title else R.string.settings_auto_formats_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val labels = if (range) Selection.entries.map { it.titleRes } else Filter.entries.map { it.titleRes }
                    labels.forEachIndexed { i, titleRes ->
                        Row(Modifier.fillMaxWidth().clickable {
                            vm.edit { if (range) it.withRule(Selection.entries[i]).copy(auto = Selection.entries[i] != Selection.MANUAL)
                                else it.copy(filter = Filter.entries[i]) }
                            editing = ""
                        }.padding(vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton((if (range) opts.rule.ordinal else opts.filter.ordinal) == i, null)
                            Spacer(Modifier.width(12.dp))
                            Text(stringResource(titleRes))
                        }
                    }
                    Text(stringResource(when {
                        !range -> R.string.settings_filter_hint
                        opts.mode == Mode.READER -> R.string.settings_range_reader_hint
                        else -> R.string.settings_range_tether_hint
                    }), color = Muted, fontSize = 13.sp)
                }
            }, confirmButton = { TextButton({ editing = "" }) { Text(stringResource(R.string.action_close)) } })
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
    Item(stringResource(R.string.settings_notification),
        stringResource(if (enabled) R.string.settings_notification_on else R.string.settings_notification_off)) {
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
        IconButton(back, Modifier.align(Alignment.CenterStart)) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.action_back))
        }
        Text(title, Modifier.align(Alignment.Center), fontWeight = FontWeight.Medium, fontSize = 17.sp,
            letterSpacing = .5.sp)
    }
    HorizontalDivider(color = Divider, thickness = .5.dp)
}

@Composable internal fun Guide(back: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        SubTitle(stringResource(R.string.xt5_connection_guide), back)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 500.dp
            val artWidth = if (maxWidth < 640.dp) .28f else .35f
            Row(Modifier.fillMaxSize().padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (wide) ConnectionArt(Modifier.fillMaxWidth(artWidth).fillMaxHeight().padding(bottom = 28.dp))
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 30.dp)) {
                    if (!wide) ConnectionArt(Modifier.fillMaxWidth().height(155.dp))
                    GuideStep("01", stringResource(R.string.guide_step1_title), stringResource(R.string.guide_step1_body))
                    GuideStep("02", stringResource(R.string.guide_step2_title), stringResource(R.string.guide_step2_body))
                    GuideStep("03", stringResource(R.string.guide_step3_title), stringResource(R.string.guide_step3_body))
                    Text(stringResource(R.string.guide_warning), Modifier.padding(vertical = 12.dp), color = Amber,
                        fontSize = 14.sp, lineHeight = 22.sp)
                    GuideStep("04", stringResource(R.string.guide_step4_title), stringResource(R.string.guide_step4_body))
                    GuideStep("05", stringResource(R.string.guide_step5_title), stringResource(R.string.guide_step5_body))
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
        SubTitle(stringResource(R.string.settings_usb_diagnostics), back)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)
            .padding(bottom = 30.dp)) {
            if (state.message.isNotEmpty()) Text(state.message, color = if (state.phase == Phase.ERROR) Error else Muted)
            DiagnosticBlock(stringResource(R.string.diagnostics_usb_device), usb)
            DiagnosticBlock(stringResource(R.string.diagnostics_capabilities), vm.diagnostics.capability(state.camera))
            Section(stringResource(R.string.diagnostics_log_section))
            Primary(stringResource(R.string.diagnostics_export_action), Icons.Outlined.FileDownload, Modifier.fillMaxWidth()) {
                picker.launch("Fujilink-USB.txt")
            }
            Text(stringResource(R.string.diagnostics_export_note),
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 9.dp))
            DiagnosticBlock(stringResource(R.string.diagnostics_recent), events.joinToString("\n").ifEmpty {
                stringResource(R.string.diagnostics_empty)
            })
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
