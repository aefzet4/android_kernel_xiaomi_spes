package com.th0rgal.razrairdrop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Foreground service (connectedDevice type) that runs the actual AirDrop transfer
 * so the user can close ShareActivity immediately after tapping a peer.
 *
 * Start via [AirDropTransferService.startSend] / [AirDropTransferService.startSendUrl].
 * The service handles staging-dir cleanup when the transfer finishes.
 */
class AirDropTransferService : Service() {

    companion object {
        private const val CHANNEL_ID = "airdrop_transfer"
        private const val NOTIF_ID = 8772

        private const val EXTRA_PEER_ID = "peer_id"
        private const val EXTRA_PEER_NAME = "peer_name"
        private const val EXTRA_PEER_MAC = "peer_mac"
        private const val EXTRA_PEER_RSSI = "peer_rssi"
        private const val EXTRA_PEER_VIA_AIRDROP = "peer_via_airdrop"
        private const val EXTRA_PEER_KIND = "peer_kind"
        private const val EXTRA_FILE_PATHS = "file_paths"
        private const val EXTRA_URL = "url"
        private const val EXTRA_STAGING_DIR = "staging_dir"

        fun startSend(
            context: Context,
            peer: AirDropPeer,
            filePaths: List<String>,
            stagingDir: File?,
        ) {
            val intent = buildBaseIntent(context, peer, stagingDir).apply {
                putStringArrayListExtra(EXTRA_FILE_PATHS, ArrayList(filePaths))
            }
            context.startForegroundService(intent)
        }

        fun startSendUrl(
            context: Context,
            peer: AirDropPeer,
            url: String,
            stagingDir: File?,
        ) {
            val intent = buildBaseIntent(context, peer, stagingDir).apply {
                putExtra(EXTRA_URL, url)
            }
            context.startForegroundService(intent)
        }

        private fun buildBaseIntent(context: Context, peer: AirDropPeer, stagingDir: File?) =
            Intent(context, AirDropTransferService::class.java).apply {
                putExtra(EXTRA_PEER_ID, peer.id)
                putExtra(EXTRA_PEER_NAME, peer.name)
                putExtra(EXTRA_PEER_MAC, peer.mac)
                peer.rssi?.let { putExtra(EXTRA_PEER_RSSI, it) }
                putExtra(EXTRA_PEER_VIA_AIRDROP, peer.discoveredViaAirDrop)
                putExtra(EXTRA_PEER_KIND, peer.kind.name)
                stagingDir?.absolutePath?.let { putExtra(EXTRA_STAGING_DIR, it) }
            }
    }

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val peerId = intent.getStringExtra(EXTRA_PEER_ID) ?: ""
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: ""
        val peerMac = intent.getStringExtra(EXTRA_PEER_MAC)
        val peerRssi = if (intent.hasExtra(EXTRA_PEER_RSSI)) intent.getIntExtra(EXTRA_PEER_RSSI, 0) else null
        val peerViaAirDrop = intent.getBooleanExtra(EXTRA_PEER_VIA_AIRDROP, false)
        val peerKind = runCatching {
            DeviceKind.valueOf(intent.getStringExtra(EXTRA_PEER_KIND) ?: "OTHER")
        }.getOrDefault(DeviceKind.OTHER)
        val stagingDirPath = intent.getStringExtra(EXTRA_STAGING_DIR)
        val stagingDir = stagingDirPath?.let { File(it) }

        val peer = AirDropPeer(
            id = peerId,
            name = peerName,
            mac = peerMac,
            rssi = peerRssi,
            discoveredViaAirDrop = peerViaAirDrop,
            kind = peerKind,
        )

        val filePaths = intent.getStringArrayListExtra(EXTRA_FILE_PATHS)
        val url = intent.getStringExtra(EXTRA_URL)

        val displayName = peerName.ifBlank { peerMac ?: peerId }
        startFg("Sending to $displayName\u2026")

        scope.launch {
            val pollJob = launch {
                while (isActive) {
                    delay(500)
                    val tp = AirDropController.readTransferProgress() ?: continue
                    if (tp.active && tp.direction == "send") {
                        val detail = buildString {
                            append(formatTransferBytes(tp.bytesDone))
                            if (tp.bytesTotal > 0L) {
                                append(" / ").append(formatTransferBytes(tp.bytesTotal))
                            }
                            if (tp.speedBps > 0L) {
                                append(" · ").append(formatTransferSpeed(tp.speedBps))
                            }
                        }
                        updateNotificationProgress(
                            title = "Sending to $displayName",
                            contentText = detail,
                            percent = tp.percent,
                        )
                    }
                }
            }

            val result = when {
                filePaths != null -> AirDropController.sendFiles(peer, filePaths)
                url != null -> AirDropController.sendUrl(peer, url)
                else -> SendResult(false, "No payload")
            }

            pollJob.cancel()

            // Clean up staging dir now that transfer is complete
            runCatching { stagingDir?.deleteRecursively() }
            runCatching { AirDropController.releaseRadio() }

            updateNotificationDone(displayName, result)
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        job.cancel()
    }

    // ── Notification helpers ──────────────────────────────────────────────────

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "AirDrop Transfer Progress",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Live transfer progress for outgoing AirDrop sends"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun startFg(contentText: String) {
        val notif = buildProgressNotif(contentText, ongoing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotificationProgress(title: String, contentText: String, percent: Int) {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return
        val notif = buildProgressNotif(contentText, ongoing = true, title = title, percent = percent)
        NotificationManagerCompat.from(this).notify(NOTIF_ID, notif)
    }

    private fun updateNotificationDone(displayName: String, result: SendResult) {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return
        val text = if (result.ok) "Sent to $displayName" else "Failed: ${result.message.take(80)}"
        val notif = buildProgressNotif(text, ongoing = false)
        NotificationManagerCompat.from(this).notify(NOTIF_ID, notif)
    }

    private fun buildProgressNotif(
        contentText: String,
        ongoing: Boolean,
        title: String = "AirDrop",
        percent: Int = -1,
    ): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(tapIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (ongoing) {
            val cancelIntent = PendingIntent.getBroadcast(
                this,
                4,
                Intent(this, AirDropBroadcastReceiver::class.java)
                    .setAction(AirDropBroadcastReceiver.ACTION_CANCEL_TRANSFER),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setProgress(100, percent.coerceIn(0, 100), percent < 0)
                .addAction(0, "Cancel", cancelIntent)
        } else {
            builder.setProgress(0, 0, false).setAutoCancel(true)
        }
        return builder.build()
    }

    private fun formatTransferBytes(bytes: Long): String = when {
        bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
        bytes >= 1_024L -> "%.1f KB".format(bytes / 1_024.0)
        else -> "$bytes B"
    }

    private fun formatTransferSpeed(bps: Long): String = when {
        bps >= 1_048_576L -> "%.1f MB/s".format(bps / 1_048_576.0)
        bps >= 1_024L -> "${bps / 1_024L} KB/s"
        else -> "$bps B/s"
    }
}
