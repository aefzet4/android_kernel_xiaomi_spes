package com.th0rgal.razrairdrop

import android.content.ComponentName
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.th0rgal.razrairdrop.ui.theme.RazrAirDropTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private sealed interface SharePayload {
    data class Files(val uris: List<Uri>, val displayNames: List<String>) : SharePayload
    data class Link(val url: String) : SharePayload
    data object Empty : SharePayload
}

private enum class PeerState { IDLE, SENDING, SENT, FAILED }

class ShareActivity : ComponentActivity() {

    private var stagingDir: File? = null
    private var transferHandedOff = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val payload = extractPayload(intent)
        AirDropBleWake.setShareActive(this, true)
        AirDropController.readCachedState()?.let { state ->
            AirDropBleWake.setDiscoverableActive(this, state.discoverable)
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
                ShareSheetScreen(
                    payload = payload,
                    stageFiles = { uris -> stageContentUris(uris) },
                    onHandOffToService = { peer, filePaths, url ->
                        transferHandedOff = true
                        val dir = stagingDir
                        stagingDir = null
                        if (filePaths != null) {
                            AirDropTransferService.startSend(this, peer, filePaths, dir)
                        } else if (url != null) {
                            AirDropTransferService.startSendUrl(this, peer, url, dir)
                        }
                        runCatching {
                            startActivity(
                                Intent(this, MainActivity::class.java).addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                                )
                            )
                        }
                    },
                    onOpenAndroidQuickShare = {
                        val forwarded = Intent(intent).apply {
                            component = ComponentName(
                                "com.google.android.gms",
                                "com.google.android.gms.nearby.sharing.main.MainActivity",
                            )
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { startActivity(forwarded) }
                        finish()
                    },
                    onDismiss = { finish() },
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        AirDropController.readCachedState()?.let { state ->
            AirDropBleWake.setDiscoverableActive(this, state.discoverable)
        }
        AirDropBleWake.setShareActive(this, false)
        if (!transferHandedOff) {
            val dirToClean = stagingDir
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { dirToClean?.deleteRecursively() }
                AirDropController.releaseRadio()
            }
        }
    }

    private fun extractPayload(intent: Intent?): SharePayload {
        if (intent == null) return SharePayload.Empty
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = getParcelableUri(intent, Intent.EXTRA_STREAM)
                if (streamUri != null) {
                    SharePayload.Files(listOf(streamUri), listOf(queryDisplayName(streamUri)))
                } else {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                    if (text.startsWith("http://") || text.startsWith("https://")) {
                        SharePayload.Link(text)
                    } else if (text.isNotBlank()) {
                        val dir = File(cacheDir, "share-${System.currentTimeMillis()}").apply { mkdirs() }
                        stagingDir = dir
                        val txtFile = File(dir, "shared-note.txt").apply { writeText(text) }
                        SharePayload.Files(listOf(Uri.fromFile(txtFile)), listOf("shared-note.txt"))
                    } else {
                        SharePayload.Empty
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = getParcelableUriList(intent, Intent.EXTRA_STREAM)
                if (uris.isNotEmpty()) {
                    SharePayload.Files(uris, uris.map { queryDisplayName(it) })
                } else {
                    SharePayload.Empty
                }
            }
            else -> SharePayload.Empty
        }
    }

    @Suppress("DEPRECATION")
    private fun getParcelableUri(intent: Intent, key: String): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            intent.getParcelableExtra(key)
        }

    @Suppress("DEPRECATION")
    private fun getParcelableUriList(intent: Intent, key: String): List<Uri> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(key, Uri::class.java).orEmpty()
        } else {
            intent.getParcelableArrayListExtra<Uri>(key).orEmpty()
        }

    private fun queryDisplayName(uri: Uri): String {
        if (uri.scheme == "file") {
            return uri.lastPathSegment ?: "file"
        }
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "shared-file" } ?: "shared-file"
    }

    private suspend fun stageContentUris(uris: List<Uri>): List<String> = withContext(Dispatchers.IO) {
        val dir = File(cacheDir, "airdrop-stage-${System.currentTimeMillis()}").apply { mkdirs() }
        stagingDir = dir
        val usedNames = hashSetOf<String>()
        buildList {
            for (uri in uris) {
                if (uri.scheme == "file" && uri.path != null) {
                    add(uri.path!!)
                    continue
                }
                val rawName = queryDisplayName(uri)
                    .replace(Regex("[/\\\\\u0000]"), "_")
                    .ifBlank { "file" }
                var safeName = rawName
                var n = 2
                while (!usedNames.add(safeName)) {
                    val dot = rawName.lastIndexOf('.')
                    safeName = if (dot > 0) {
                        "${rawName.substring(0, dot)}_$n${rawName.substring(dot)}"
                    } else {
                        "${rawName}_$n"
                    }
                    n++
                }
                val outFile = File(dir, safeName)
                contentResolver.openInputStream(uri)?.use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
                if (outFile.exists()) {
                    add(outFile.absolutePath)
                }
            }
        }
    }
}

@Composable
private fun ShareSheetScreen(
    payload: SharePayload,
    stageFiles: suspend (List<Uri>) -> List<String>,
    onHandOffToService: (peer: AirDropPeer, filePaths: List<String>?, url: String?) -> Unit,
    onOpenAndroidQuickShare: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    var peers by remember { mutableStateOf<List<AirDropPeer>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var statusMessage by remember { mutableStateOf("Starting AirDrop & scanning…") }
    var peerStates by remember { mutableStateOf<Map<String, PeerState>>(emptyMap()) }
    var transferStarted by remember { mutableStateOf(false) }

    fun scanPeers() {
        scope.launch {
            scanning = true
            statusMessage = "Scanning for nearby AirDrop devices…"
            val state = AirDropController.ensureRadio()
            AirDropBleWake.setDiscoverableActive(context, state.discoverable)
            if (!state.moduleInstalled || !state.rootAvailable) {
                statusMessage = state.lastError.ifBlank { "AirDrop backend unavailable" }
                scanning = false
                return@launch
            }
            val (found, err) = AirDropController.browse(5)
            peers = found
            peerStates = found.associate { it.id to PeerState.IDLE }
            statusMessage = when {
                err != null -> err
                found.isEmpty() -> "No receivers found. Set AirDrop to Everyone on the Apple device."
                else -> "Tap a device to send"
            }
            scanning = false
        }
    }

    LaunchedEffect(Unit) {
        if (payload is SharePayload.Empty) {
            scanning = false
            statusMessage = "Nothing shareable in intent"
        } else {
            scanPeers()
        }
    }

    LaunchedEffect(transferStarted) {
        if (transferStarted) {
            delay(500)
            onDismiss()
        }
    }

    val payloadSummary = when (payload) {
        is SharePayload.Files -> if (payload.displayNames.size == 1) {
            payload.displayNames.first()
        } else {
            "${payload.displayNames.size} files (${payload.displayNames.first()} + ${payload.displayNames.size - 1} more)"
        }
        is SharePayload.Link -> payload.url
        SharePayload.Empty -> "No content"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = false, onClick = {})
                .navigationBarsPadding(),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = colors.surfaceContainerLow,
            tonalElevation = 2.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 32.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(colors.outlineVariant),
                )

                Spacer(Modifier.height(14.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Quick Share",
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.onSurface,
                        )
                        Text(
                            text = payloadSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                if (scanning) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (!scanning && payload !is SharePayload.Empty) {
                        TextButton(onClick = { scanPeers() }) {
                            Text("Rescan")
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                if (peers.isEmpty()) {
                    Text(
                        text = if (scanning) "Looking for nearby devices…" else "No devices found",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 28.dp),
                    )
                } else {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(peers, key = { it.id }) { peer ->
                            val state = peerStates[peer.id] ?: PeerState.IDLE
                            val canTap = !scanning &&
                                peerStates.values.none { it == PeerState.SENDING } &&
                                state == PeerState.IDLE &&
                                payload !is SharePayload.Empty

                            AirDropPeerCell(
                                peer = peer,
                                state = state,
                                clickable = canTap,
                                onClick = {
                                    scope.launch {
                                        peerStates = peerStates + (peer.id to PeerState.SENDING)
                                        statusMessage = "Sending to ${peer.displayTitle}…"
                                        val filePaths: List<String>?
                                        val url: String?
                                        when (payload) {
                                            is SharePayload.Files -> {
                                                filePaths = stageFiles(payload.uris)
                                                url = null
                                            }
                                            is SharePayload.Link -> {
                                                filePaths = null
                                                url = payload.url
                                            }
                                            SharePayload.Empty -> {
                                                filePaths = null
                                                url = null
                                            }
                                        }
                                        onHandOffToService(peer, filePaths, url)
                                        statusMessage = "Sending in background (see notification)"
                                        transferStarted = true
                                    }
                                },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))

                FilledTonalButton(
                    onClick = onOpenAndroidQuickShare,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Devices,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Send to Android / Windows (Quick Share)")
                }
            }
        }
    }
}

@Composable
private fun AirDropPeerCell(
    peer: AirDropPeer,
    state: PeerState,
    clickable: Boolean,
    onClick: () -> Unit,
    avatarSize: Dp = 64.dp,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .width(avatarSize + 20.dp)
            .clickable(enabled = clickable, onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .size(avatarSize)
                .clip(CircleShape)
                .background(
                    when (state) {
                        PeerState.SENDING -> colors.primaryContainer
                        PeerState.SENT -> colors.tertiaryContainer
                        PeerState.FAILED -> colors.errorContainer
                        PeerState.IDLE -> if (peer.discoveredViaAirDrop) {
                            colors.primaryContainer
                        } else {
                            colors.surfaceContainerHighest
                        }
                    }
                ),
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                PeerState.SENDING -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.5.dp,
                        color = colors.onPrimaryContainer,
                    )
                }
                PeerState.SENT -> {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = "Sent",
                        tint = colors.onTertiaryContainer,
                        modifier = Modifier.size(30.dp),
                    )
                }
                PeerState.FAILED -> {
                    Icon(
                        imageVector = Icons.Rounded.Error,
                        contentDescription = "Failed",
                        tint = colors.onErrorContainer,
                        modifier = Modifier.size(30.dp),
                    )
                }
                PeerState.IDLE -> {
                    Icon(
                        imageVector = peer.kind.toIcon(),
                        contentDescription = peer.displayTitle,
                        tint = if (peer.discoveredViaAirDrop) {
                            colors.onPrimaryContainer
                        } else {
                            colors.onSurfaceVariant
                        },
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        }

        Text(
            text = peer.displayTitle,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )

        val caption = when (state) {
            PeerState.SENDING -> "Sending…"
            PeerState.SENT -> "Sent"
            PeerState.FAILED -> "Failed"
            PeerState.IDLE -> if (peer.discoveredViaAirDrop) {
                "AirDrop"
            } else {
                peer.rssi?.let { "$it dBm" } ?: "AWDL"
            }
        }
        Text(
            text = caption,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

private fun DeviceKind.toIcon(): ImageVector = when (this) {
    DeviceKind.PHONE -> Icons.Rounded.Smartphone
    DeviceKind.LAPTOP -> Icons.Rounded.LaptopMac
    DeviceKind.TABLET -> Icons.Rounded.TabletMac
    DeviceKind.OTHER -> Icons.Rounded.Devices
}
