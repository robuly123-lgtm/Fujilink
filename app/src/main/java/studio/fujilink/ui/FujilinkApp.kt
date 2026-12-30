package studio.fujilink.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import studio.fujilink.MainViewModel
import studio.fujilink.R
import studio.fujilink.core.*
import studio.fujilink.usb.Consent
import studio.fujilink.usb.RecordingTarget

private enum class Tab(@StringRes val titleRes: Int) {
    MONITOR(R.string.tab_monitor), HOME(R.string.tab_connection), CAMERA(R.string.tab_camera),
    QUEUE(R.string.tab_queue), LOCAL(R.string.tab_local), SETTINGS(R.string.tab_settings)
}

@Composable internal fun FujilinkApp(vm: MainViewModel) {
    MaterialTheme(colorScheme = Scheme, shapes = CameraShapes) {
        val link by vm.link.collectAsStateWithLifecycle()
        val choosing by vm.choosingMode.collectAsStateWithLifecycle()
        if (choosing) {
            ModePicker(vm)
            return@MaterialTheme
        }
        val saved by vm.settings.collectAsStateWithLifecycle()
        val settings = saved.forSession(link.photosOnly && (link.connected || link.busy),
            link.verifiedTransfer && link.connected)
        val newest by vm.newest.collectAsStateWithLifecycle()
        val count by vm.count.collectAsStateWithLifecycle()
        val latest by vm.latest.collectAsStateWithLifecycle()
        val received by vm.received.collectAsStateWithLifecycle()
        val notice by vm.notice.collectAsStateWithLifecycle()
        val launch by vm.monitorLaunch.collectAsStateWithLifecycle()
        var tab by rememberSaveable(launch) { mutableStateOf(Tab.MONITOR) }
        var favorites by rememberSaveable(tab) { mutableStateOf(false) }
        var sub by rememberSaveable(launch) { mutableStateOf("") }
        var viewing by rememberSaveable(launch) { mutableStateOf<String?>(null) }
        var disconnect by rememberSaveable(launch) { mutableStateOf(false) }
        val snack = remember { SnackbarHostState() }
        var openedSession by rememberSaveable { mutableStateOf<Long?>(null) }
        LaunchedEffect(link.connected, link.monitorSession) {
            if (!link.connected) {
                if (tab == Tab.MONITOR) viewing = null
                disconnect = false
            } else if (link.monitorSession != null && link.monitorSession != openedSession) {
                openedSession = link.monitorSession
                vm.fillCaptures.value = true
                vm.openMonitor()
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
                if (settings.autoPreview && link.connected && !link.liveSupported &&
                    tab == Tab.HOME && sub.isEmpty() && viewing == null) viewing = hash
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
                // A burst can advance received before the first Room list arrives.
                val selected = remember(hash) {
                    received?.photo?.takeIf { it.sha256 == hash } ?: newest?.takeIf { it.sha256 == hash }
                }
                val available = if (photos.any { it.sha256 == hash }) photos
                    else listOfNotNull(selected)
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
                                Text(stringResource(R.string.back_to_monitor), Modifier.padding(start = 6.dp), fontSize = 14.sp)
                            }
                            Text(stringResource(tab.titleRes), Modifier.align(Alignment.Center), fontSize = 17.sp,
                                letterSpacing = .5.sp, fontWeight = FontWeight.Medium)
                            Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
                                when (tab) {
                                    Tab.CAMERA -> if (link.connected) IconButton(vm::refresh) {
                                        Icon(Icons.Outlined.Refresh, stringResource(R.string.action_rescan))
                                    }
                                    Tab.LOCAL -> IconToggleButton(favorites, { favorites = it }) {
                                        Icon(if (favorites) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                                            stringResource(R.string.action_favorites_only), tint = if (favorites) Green else White)
                                    }
                                    Tab.QUEUE -> {
                                        val paused by vm.paused.collectAsStateWithLifecycle()
                                        if (count > 0 || paused) TextButton(vm::pause) {
                                            Text(stringResource(if (paused) R.string.action_resume else R.string.action_pause))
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
        if (link.phase == Phase.CONFIRM) key(link.usbName, link.xt5Confirmation) {
            val prompt = link
            val paused by vm.paused.collectAsStateWithLifecycle()
            RiskDialog(settings.useViewfinder, prompt.xt5Confirmation != null, paused, vm::pause, vm::disconnect) {
                vm.confirm(prompt, it)
            }
        }
        if (disconnect) {
            AlertDialog(onDismissRequest = { disconnect = false }, title = { Text(stringResource(R.string.disconnect_title)) },
                text = { Text(stringResource(if (link.sessionMode == Mode.TETHER)
                    R.string.disconnect_tether_message else R.string.disconnect_reader_message)) },
                confirmButton = { TextButton({ disconnect = false; vm.disconnect() }) {
                    Text(stringResource(R.string.action_disconnect), color = Error) } },
                dismissButton = { TextButton({ disconnect = false }) { Text(stringResource(R.string.action_cancel)) } })
        }
    }
}

@Composable private fun ModePicker(vm: MainViewModel) {
    ImmersiveBars()
    Box(Modifier.fillMaxSize().background(Ink).windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 800.dp).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Fujilink", color = Green, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.choose_capture_mode), Modifier.padding(start = 16.dp),
                    fontSize = 15.sp, color = White)
            }
            Spacer(Modifier.height(14.dp))
            TwoColumns({
                ModeCard(R.string.mode_instant, R.string.mode_instant_detail, Icons.Outlined.PhotoLibrary, true) {
                    vm.chooseMode(Mode.TETHER, false)
                }
            }, {
                ModeCard(R.string.mode_live, R.string.mode_live_detail, Icons.Outlined.CenterFocusStrong, false) {
                    vm.chooseMode(Mode.TETHER, true)
                }
            })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.WarningAmber, null, Modifier.size(17.dp), tint = Amber)
                Text(stringResource(R.string.start_card_warning), Modifier.weight(1f).padding(horizontal = 8.dp),
                    fontSize = 12.sp, lineHeight = 17.sp, color = Amber)
                TextButton({ vm.chooseMode(Mode.READER, false) }) {
                    Icon(Icons.Outlined.SdCard, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.mode_reader), Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

@Composable private fun ModeCard(@StringRes title: Int, @StringRes hint: Int, icon: ImageVector,
                                 primary: Boolean, select: () -> Unit) {
    Surface(onClick = select, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
        color = if (primary) Scheme.primaryContainer else Panel, shape = CardShape,
        border = BorderStroke(1.dp, if (primary) Green else Divider)) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 15.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(26.dp), tint = Green)
                Text(stringResource(title), Modifier.weight(1f).padding(start = 12.dp),
                    color = White, fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                Icon(Icons.Outlined.ChevronRight, null, tint = Green)
            }
            Text(stringResource(hint), Modifier.padding(top = 10.dp), color = White,
                fontSize = 13.sp, lineHeight = 19.sp, minLines = 2)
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
            Icon(Icons.Outlined.MoreHoriz, stringResource(R.string.action_more_tools), tint = White)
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
                            text = { Text(item?.let { stringResource(it.titleRes) } ?: stringResource(R.string.xt5_connection_guide),
                                fontSize = 15.sp, fontWeight = FontWeight.Normal) },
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

@Composable internal fun RiskDialog(
    useViewfinder: Boolean, xt5: Boolean, paused: Boolean,
    resume: () -> Unit, cancel: () -> Unit, connect: (Consent) -> Unit,
) {
    var agreed by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(RecordingTarget.UNCHANGED) }
    var priority by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var monitor by remember(useViewfinder) { mutableStateOf(useViewfinder) }
    var previewCleanup by remember { mutableStateOf(false) }
    val needsTransfer = recording != RecordingTarget.UNCHANGED
    val changesSettings = needsTransfer || priority
    val confirmed = !changesSettings || agreed
    val targets = stringArrayResource(R.array.recording_targets)
    fun start(release: Boolean) {
        if (!confirmed || (paused && (needsTransfer || release))) return
        connect(Consent(recording, priority, monitor, monitor && previewCleanup, releaseStills = release))
    }
    Dialog(onDismissRequest = cancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(horizontal = 18.dp, vertical = 8.dp).widthIn(max = 640.dp).fillMaxWidth(),
            color = Panel, shape = CardShape) {
            Column(Modifier.padding(horizontal = 22.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.WarningAmber, null, tint = Amber)
                    Text(stringResource(R.string.risk_title), Modifier.padding(start = 9.dp), fontSize = 19.sp, fontWeight = FontWeight.Medium)
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 8.dp)) {
                    Text(stringResource(R.string.risk_body),
                        color = White, fontSize = 15.sp, lineHeight = 21.sp)
                    if (!monitor) Text(stringResource(R.string.risk_viewfinder_off),
                        Modifier.padding(top = 4.dp), color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
                    if (xt5) {
                        RecordingPicker(recording, targets) { recording = it; agreed = false }
                        if (paused) TextButton(resume) {
                            Text(stringResource(R.string.queue_paused) + " · " + stringResource(R.string.action_resume))
                        }
                        Text(stringResource(R.string.risk_release_note), Modifier.padding(top = 5.dp),
                            color = Amber, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    if (xt5 && monitor) {
                        HorizontalDivider(Modifier.padding(top = 9.dp), color = Divider)
                        Text(stringResource(R.string.risk_default_readonly),
                            Modifier.padding(top = 8.dp), color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
                        CheckLine(stringResource(R.string.risk_preview_cleanup), previewCleanup) { previewCleanup = it; agreed = false }
                        Text(stringResource(R.string.risk_preview_cleanup_note),
                            color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    if (xt5) TextButton({ advanced = !advanced }, contentPadding = PaddingValues(0.dp)) {
                        Text(stringResource(if (advanced) R.string.risk_options_collapse else R.string.risk_options_expand))
                        Icon(if (advanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                    }
                    if (advanced || priority || (useViewfinder && !monitor)) {
                        if (useViewfinder) CheckLine(stringResource(R.string.risk_request_live), monitor) { monitor = it; previewCleanup = false; agreed = false }
                        CheckLine(stringResource(R.string.risk_request_camera_priority), priority) { priority = it; agreed = false }
                    }
                    if (changesSettings) {
                        if (needsTransfer) Text(stringResource(R.string.meta_save_location) + " · " + targets[recording.ordinal],
                            fontSize = 13.sp, lineHeight = 17.sp,
                            color = if (recording == RecordingTarget.PHONE_ONLY) Amber else Green)
                        Text(stringResource(R.string.risk_write_warning), fontSize = 12.sp, lineHeight = 17.sp, color = Amber)
                        CheckLine(stringResource(R.string.risk_confirm), agreed) { agreed = it }
                    }
                    if (advanced) TextButton({ start(release = false) }, enabled = confirmed && !(needsTransfer && paused)) {
                        Text(stringResource(R.string.risk_apply_connect))
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(cancel) { Text(stringResource(R.string.action_cancel)) }
                    // Only this explicitly labelled action grants Still RAM release for this PTP session.
                    Button({ start(release = xt5) }, enabled = confirmed && !(xt5 && paused),
                        modifier = Modifier.weight(1f, fill = false), contentPadding = PaddingValues(14.dp, 8.dp),
                        shape = ButtonShape, colors = ButtonDefaults.buttonColors(containerColor = White, contentColor = Ink)) {
                        Text(stringResource(when {
                            xt5 -> R.string.risk_release_stills
                            useViewfinder && monitor -> R.string.risk_start_monitor
                            else -> R.string.risk_collect_only
                        }))
                    }
                }
            }
        }
    }
}

@Composable private fun RecordingPicker(selected: RecordingTarget, labels: Array<String>, select: (RecordingTarget) -> Unit) {
    Text(stringResource(R.string.meta_save_location) + " · X-T5", Modifier.padding(top = 10.dp, bottom = 5.dp),
        color = White, fontWeight = FontWeight.Medium, fontSize = 14.sp)
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        RecordingTarget.entries.forEach { target ->
            val current = selected == target
            val icon = when (target) {
                RecordingTarget.UNCHANGED -> Icons.Outlined.Tune
                RecordingTarget.PHONE_AND_CARD -> Icons.Outlined.SdCard
                RecordingTarget.PHONE_ONLY -> Icons.Outlined.Smartphone
            }
            Surface(Modifier.weight(1f).selectable(current, role = Role.RadioButton) {
                if (!current) select(target)
            }, shape = ButtonShape, border = BorderStroke(1.dp, if (current) Green else Divider),
                color = if (current) Green.copy(alpha = .12f) else Ink,
                contentColor = if (current) Green else White) {
                Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 5.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(labels[target.ordinal], fontSize = 13.sp, lineHeight = 17.sp)
                }
            }
        }
    }
    Text(stringArrayResource(R.array.recording_notes)[selected.ordinal], Modifier.padding(top = 6.dp),
        color = if (selected == RecordingTarget.PHONE_ONLY) Amber else White, fontSize = 13.sp, lineHeight = 18.sp)
}

@Composable private fun CheckLine(text: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null)
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 13.sp, lineHeight = 19.sp)
    }
}
