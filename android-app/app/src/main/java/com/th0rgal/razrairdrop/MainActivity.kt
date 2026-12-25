package com.th0rgal.razrairdrop

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.th0rgal.razrairdrop.ui.theme.RazrAirDropTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.BLUETOOTH_ADVERTISE] == true) {
            AirDropController.readCachedState()?.let { state ->
                AirDropBleWake.setDiscoverableActive(applicationContext, state.discoverable)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val missingPermissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
        }
        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }

        setContent {
            val useDark = isSystemInDarkTheme()
            SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                )
            }

            RazrAirDropTheme(darkTheme = useDark) {
                AirDropSettingsScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AirDropSettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    val initialCached = remember { AirDropController.readCachedState() }
    var state by remember { mutableStateOf(initialCached ?: AirDropState()) }
    var transfer by remember { mutableStateOf(AirDropController.readTransferProgress()) }
    var cancelling by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scannedPeers by remember { mutableStateOf<List<AirDropPeer>>(emptyList()) }
    var feedback by remember { mutableStateOf<String?>(null) }

    var nameInput by remember { mutableStateOf(state.deviceName) }
    var dirInput by remember { mutableStateOf(state.downloadDir) }
    var dirDisplayInput by remember { mutableStateOf(formatFriendlyStoragePath(state.downloadDir)) }
    var channelInput by remember { mutableIntStateOf(state.channel) }
    var autoStartInput by remember { mutableStateOf(state.autoStart) }
    var configDirty by remember { mutableStateOf(false) }

    var showLogsSheet by remember { mutableStateOf(false) }
    var logsText by remember { mutableStateOf("") }

    fun syncInputsFrom(s: AirDropState) {
        if (!configDirty) {
            nameInput = s.deviceName
            dirInput = s.downloadDir
            dirDisplayInput = formatFriendlyStoragePath(s.downloadDir)
            channelInput = s.channel
            autoStartInput = s.autoStart
        }
    }

    fun applyState(s: AirDropState, syncInputs: Boolean = true) {
        state = s
        if (syncInputs) {
            syncInputsFrom(s)
        }
        AirDropBleWake.setDiscoverableActive(context, s.discoverable)
    }

    // Poll live transfer.json every 500ms for smooth progress & speed display
    LaunchedEffect(Unit) {
        while (true) {
            transfer = AirDropController.readTransferProgress()
            delay(500)
        }
    }

    // Respect current Off/Ask/Auto state on launch; never force-pause normal Wi-Fi
    LaunchedEffect(Unit) {
        initialCached?.let { AirDropBleWake.setDiscoverableActive(context, it.discoverable) }
        applyState(AirDropController.getStatus())
        while (true) {
            delay(3500)
            if (!busy && !scanning) {
                val fresh = AirDropController.readCachedState() ?: AirDropController.getStatus()
                applyState(fresh)
            }
        }
    }

    val effectivePeers = remember(state.peers, scannedPeers) {
        val byKey = linkedMapOf<String, AirDropPeer>()
        scannedPeers.forEach { byKey[it.mac ?: it.id] = it }
        state.peers.forEach { p ->
            val key = p.mac ?: p.id
            val existing = byKey[key]
            if (existing == null) {
                byKey[key] = p
            } else {
                byKey[key] = existing.copy(
                    name = existing.name.ifBlank { p.name },
                    rssi = p.rssi ?: existing.rssi,
                )
            }
        }
        byKey.values.toList()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "AirDrop",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    IconButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                applyState(AirDropController.getStatus())
                                busy = false
                            }
                        },
                        enabled = !busy,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh status",
                        )
                    }
                    IconButton(
                        onClick = {
                            showLogsSheet = true
                            scope.launch {
                                logsText = "Loading logs…"
                                logsText = AirDropController.readLogs()
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = "Logs",
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.background,
                    titleContentColor = colors.onBackground,
                ),
            )
        },
        containerColor = colors.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Hero Status Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (state.discoverable) {
                        colors.primaryContainer
                    } else {
                        colors.surfaceContainerHigh
                    },
                ),
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    !state.rootAvailable -> "Root Required"
                                    !state.moduleInstalled -> "Module Not Installed"
                                    busy -> "Updating…"
                                    state.discoverable -> "Discoverable"
                                    else -> "Off"
                                },
                                style = MaterialTheme.typography.headlineSmall,
                                color = if (state.discoverable) {
                                    colors.onPrimaryContainer
                                } else {
                                    colors.onSurface
                                },
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = when {
                                    !state.rootAvailable -> "Grant su access in KernelSU"
                                    !state.moduleInstalled -> "Install spesn-airdrop KernelSU module"
                                    state.discoverable -> "${state.deviceName} · ${state.mode.label} · Normal Wi-Fi paused"
                                    else -> "Normal Wi-Fi active"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (state.discoverable) {
                                    colors.onPrimaryContainer.copy(alpha = 0.8f)
                                } else {
                                    colors.onSurfaceVariant
                                },
                            )
                        }

                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.5.dp,
                            )
                        } else {
                            Switch(
                                checked = state.discoverable,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        busy = true
                                        feedback = null
                                        val nextMode = if (enabled) {
                                            state.preferredMode.takeIf { it != ReceiveMode.OFF }
                                                ?: ReceiveMode.ASK
                                        } else {
                                            ReceiveMode.OFF
                                        }
                                        applyState(AirDropController.setMode(nextMode, context))
                                        busy = false
                                    }
                                },
                                enabled = state.moduleInstalled && state.rootAvailable,
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AssistChip(
                            onClick = {},
                            label = { Text("Ch ${state.channel} · ${state.freq} MHz") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Wifi,
                                    contentDescription = null,
                                    modifier = Modifier.size(AssistChipDefaults.IconSize),
                                )
                            },
                        )
                        AssistChip(
                            onClick = {},
                            label = { Text("${effectivePeers.size} peers") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Devices,
                                    contentDescription = null,
                                    modifier = Modifier.size(AssistChipDefaults.IconSize),
                                )
                            },
                        )
                    }

                    val banner = feedback ?: state.lastError.takeIf { it.isNotBlank() }
                    if (banner != null) {
                        Text(
                            text = banner,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.lastError.isNotBlank() && feedback == null) {
                                colors.error
                            } else {
                                colors.onSurfaceVariant
                            },
                        )
                    }
                }
            }

            // Live Transfer Progress Card (both Send and Receive)
            val activeTransfer = transfer?.takeIf { it.active }
            if (activeTransfer != null) {
                val isSend = activeTransfer.direction == "send"
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = colors.secondaryContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = if (isSend) Icons.Rounded.FileUpload else Icons.Rounded.FileDownload,
                                contentDescription = null,
                                tint = colors.onSecondaryContainer,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (isSend) {
                                        "Sending to ${activeTransfer.peer.ifBlank { "Apple device" }}"
                                    } else {
                                        "Receiving from ${activeTransfer.peer.ifBlank { "Apple device" }}"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = colors.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (activeTransfer.file.isNotBlank()) {
                                    Text(
                                        text = activeTransfer.file,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSecondaryContainer.copy(alpha = 0.8f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (activeTransfer.percent in 0..100) {
                                Text(
                                    text = "${activeTransfer.percent}%",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = colors.onSecondaryContainer,
                                )
                            }
                        }

                        if (activeTransfer.percent in 0..100) {
                            LinearProgressIndicator(
                                progress = { activeTransfer.percent / 100f },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            val bytesText = buildString {
                                append(formatBytesUi(activeTransfer.bytesDone))
                                if (activeTransfer.bytesTotal > 0L) {
                                    append(" / ").append(formatBytesUi(activeTransfer.bytesTotal))
                                }
                                if (activeTransfer.speedBps > 0L) {
                                    append(" · ").append(formatSpeedUi(activeTransfer.speedBps))
                                }
                            }
                            Text(
                                text = bytesText,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = colors.onSecondaryContainer,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        cancelling = true
                                        AirDropController.cancelTransfer(context)
                                        transfer = AirDropController.readTransferProgress()
                                        cancelling = false
                                    }
                                },
                                enabled = !cancelling,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                            ) {
                                Text(if (cancelling) "Cancelling…" else "Cancel")
                            }
                        }
                    }
                }
            }

            // Incoming Transfer Card
            if (state.pendingRequest.isNotBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = colors.tertiaryContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "Incoming Transfer",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.onTertiaryContainer,
                        )
                        Text(
                            text = state.pendingRequest,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onTertiaryContainer,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        AirDropController.declineIncoming(context)
                                        applyState(AirDropController.getStatus(), syncInputs = false)
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Decline")
                            }
                            Button(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        AirDropController.acceptIncoming(context)
                                        applyState(AirDropController.getStatus(), syncInputs = false)
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Accept")
                            }
                        }
                    }
                }
            }

            // Receiving Mode
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Receiving Mode",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.primary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                val modes = listOf(ReceiveMode.OFF, ReceiveMode.ASK, ReceiveMode.AUTO)
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { index, mode ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = modes.size,
                            ),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    feedback = null
                                    applyState(AirDropController.setMode(mode, context))
                                    busy = false
                                }
                            },
                            selected = state.mode == mode,
                            enabled = !busy && state.moduleInstalled && state.rootAvailable,
                            label = { Text(mode.label) },
                        )
                    }
                }
            }

            // Nearby Devices Card
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Nearby Devices",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.primary,
                    )
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                scanning = true
                                feedback = null
                                val (found, err) = AirDropController.browse(5)
                                scannedPeers = found
                                if (err != null) feedback = err
                                applyState(AirDropController.getStatus(), syncInputs = false)
                                scanning = false
                            }
                        },
                        enabled = !scanning && !busy && state.moduleInstalled && state.rootAvailable,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        if (scanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Scanning…")
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Radar,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Scan")
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = colors.surfaceContainerLow,
                    ),
                ) {
                    if (effectivePeers.isEmpty()) {
                        Text(
                            text = if (state.discoverable) {
                                "Listening on Ch ${state.channel} (${state.freq} MHz). Tap Scan to discover nearby Apple devices."
                            } else {
                                "Turn on AirDrop or tap Scan to find nearby Apple devices."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp),
                        )
                    } else {
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            effectivePeers.forEachIndexed { idx, peer ->
                                if (idx > 0) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                        color = colors.outlineVariant,
                                    )
                                }
                                ListItem(
                                    headlineContent = {
                                        Text(
                                            text = peer.displayTitle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = peer.displaySubtitle.ifBlank {
                                                if (peer.discoveredViaAirDrop) "AirDrop" else "AWDL"
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    leadingContent = {
                                        Icon(
                                            imageVector = when (peer.kind) {
                                                DeviceKind.PHONE -> Icons.Rounded.Smartphone
                                                DeviceKind.LAPTOP -> Icons.Rounded.LaptopMac
                                                DeviceKind.TABLET -> Icons.Rounded.TabletMac
                                                DeviceKind.OTHER -> Icons.Rounded.Devices
                                            },
                                            contentDescription = null,
                                            tint = if (peer.discoveredViaAirDrop) {
                                                colors.primary
                                            } else {
                                                colors.onSurfaceVariant
                                            },
                                        )
                                    },
                                    colors = ListItemDefaults.colors(
                                        containerColor = colors.surfaceContainerLow,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            // Settings Card
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.primary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = colors.surfaceContainerLow,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it; configDirty = true },
                            label = { Text("Device Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        val internalStorageHint = formatInternalStoragePath(dirInput)
                        OutlinedTextField(
                            value = dirDisplayInput,
                            onValueChange = { typed ->
                                dirDisplayInput = typed
                                dirInput = resolveRealStoragePath(typed)
                                configDirty = true
                            },
                            label = { Text("Download Directory") },
                            supportingText = { Text(internalStorageHint) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val normalizedDir = dirInput
                                .replace(Regex("^/storage/emulated/0"), "/sdcard")
                                .trimEnd('/')
                            listOf(
                                "/sdcard/Download" to "Downloads",
                                "/sdcard/Download/AirDrop" to "Downloads/AirDrop",
                            ).forEach { (preset, label) ->
                                FilterChip(
                                    selected = normalizedDir == preset,
                                    onClick = {
                                        dirInput = preset
                                        dirDisplayInput = label
                                        configDirty = true
                                    },
                                    label = { Text(label) },
                                )
                            }
                        }

                        HorizontalDivider(color = colors.outlineVariant)

                        Text(
                            text = "AWDL Social Channel",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.onSurface,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            listOf(
                                6 to "Ch 6 · 2.4 GHz (Universal)",
                                149 to "Ch 149 · 5 GHz (Fast · ID/US)",
                                44 to "Ch 44 · 5 GHz (EU / DFS)",
                            ).forEach { (ch, label) ->
                                FilterChip(
                                    selected = channelInput == ch,
                                    onClick = { channelInput = ch; configDirty = true },
                                    label = { Text(label) },
                                )
                            }
                        }

                        HorizontalDivider(color = colors.outlineVariant)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Auto-start on boot",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = "Pauses normal Wi-Fi automatically after reboot",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Switch(
                                checked = autoStartInput,
                                onCheckedChange = {
                                    autoStartInput = it
                                    configDirty = true
                                },
                            )
                        }

                        if (configDirty) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        applyState(
                                            AirDropController.setConfig(
                                                deviceName = nameInput,
                                                downloadDir = dirInput,
                                                channel = channelInput,
                                                autoStart = autoStartInput,
                                                context = context,
                                            ),
                                            syncInputs = false,
                                        )
                                        configDirty = false
                                        feedback = "Settings saved"
                                        busy = false
                                    }
                                },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Save Settings")
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }

        if (showLogsSheet) {
            ModalBottomSheet(
                onDismissRequest = { showLogsSheet = false },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Daemon & Radio Logs",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        TextButton(
                            onClick = {
                                scope.launch { logsText = AirDropController.readLogs() }
                            },
                        ) {
                            Text("Refresh")
                        }
                    }
                    if (state.awdlStatus.isNotBlank()) {
                        Text(
                            text = state.awdlStatus,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = colors.primary,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 380.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceContainerHighest)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) {
                        Text(
                            text = logsText,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

private fun formatBytesUi(bytes: Long): String = when {
    bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
    bytes >= 1_024L -> "%.1f KB".format(bytes / 1_024.0)
    else -> "$bytes B"
}

private fun formatSpeedUi(bps: Long): String = when {
    bps >= 1_048_576L -> "%.1f MB/s".format(bps / 1_048_576.0)
    bps >= 1_024L -> "${bps / 1_024L} KB/s"
    else -> "$bps B/s"
}

private fun formatFriendlyStoragePath(realPath: String): String {
    val normalized = realPath.trim().trimEnd('/')
    val rel = when {
        normalized == "/sdcard" || normalized == "/storage/emulated/0" -> ""
        normalized.startsWith("/sdcard/") -> normalized.removePrefix("/sdcard/")
        normalized.startsWith("/storage/emulated/0/") -> normalized.removePrefix("/storage/emulated/0/")
        else -> return normalized
    }
    return when {
        rel.isEmpty() -> "Internal storage"
        rel == "Download" -> "Downloads"
        rel.startsWith("Download/") -> "Downloads/${rel.removePrefix("Download/")}"
        else -> "Internal storage/$rel"
    }
}

private fun formatInternalStoragePath(realPath: String): String {
    val normalized = realPath.trim().trimEnd('/')
    val rel = when {
        normalized == "/sdcard" || normalized == "/storage/emulated/0" -> ""
        normalized.startsWith("/sdcard/") -> normalized.removePrefix("/sdcard/")
        normalized.startsWith("/storage/emulated/0/") -> normalized.removePrefix("/storage/emulated/0/")
        else -> return normalized
    }
    return if (rel.isEmpty()) "Internal storage" else "Internal storage/$rel"
}

private fun resolveRealStoragePath(displayOrRealPath: String): String {
    val trimmed = displayOrRealPath.trim().trimEnd('/')
    return when {
        trimmed.isEmpty() -> "/sdcard/Download/AirDrop"
        trimmed.startsWith("/") -> trimmed
        trimmed.equals("Internal storage", ignoreCase = true) -> "/sdcard"
        trimmed.startsWith("Internal storage/", ignoreCase = true) ->
            "/sdcard/${trimmed.substring("Internal storage/".length)}"
        trimmed.equals("Downloads", ignoreCase = true) -> "/sdcard/Download"
        trimmed.startsWith("Downloads/", ignoreCase = true) ->
            "/sdcard/Download/${trimmed.substring("Downloads/".length)}"
        else -> "/sdcard/$trimmed"
    }
}
