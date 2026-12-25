package com.th0rgal.razrairdrop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class AirDropBroadcastReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AirDropReceiver"
        const val ACTION_STATE_CHANGED = "com.th0rgal.razrairdrop.ACTION_STATE_CHANGED"
        const val ACTION_INCOMING_REQUEST = "com.th0rgal.razrairdrop.ACTION_INCOMING_REQUEST"
        const val ACTION_ACCEPT_REQUEST = "com.th0rgal.razrairdrop.ACTION_ACCEPT_REQUEST"
        const val ACTION_DECLINE_REQUEST = "com.th0rgal.razrairdrop.ACTION_DECLINE_REQUEST"
        const val ACTION_CANCEL_TRANSFER = "com.th0rgal.razrairdrop.ACTION_CANCEL_TRANSFER"
        const val ACTION_TRANSFER_PROGRESS = "com.th0rgal.razrairdrop.ACTION_TRANSFER_PROGRESS"
        private const val CHANNEL_INCOMING_ID = "airdrop_incoming"
        private const val CHANNEL_TRANSFER_ID = "airdrop_transfer"
        private const val NOTIF_ID = 8771
        private const val NOTIF_ID_SEND = 8772
        private const val NOTIF_ID_PROGRESS = 8773
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        when (intent.action) {
            ACTION_STATE_CHANGED -> {
                val cached = AirDropController.readCachedState()
                if (cached != null) {
                    AirDropBleWake.setDiscoverableActive(appCtx, cached.discoverable)
                    if (cached.pendingRequest.isBlank()) {
                        NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                    }
                } else {
                    val pending = goAsync()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            val state = AirDropController.getStatus()
                            AirDropBleWake.setDiscoverableActive(appCtx, state.discoverable)
                            if (state.pendingRequest.isBlank()) {
                                NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                            }
                        } finally {
                            pending.finish()
                        }
                    }
                }
            }
            ACTION_INCOMING_REQUEST -> {
                val summary = intent.getStringExtra("summary")
                    ?.takeIf { it.isNotBlank() }
                    ?: "Incoming AirDrop transfer"
                Log.i(TAG, "Incoming AirDrop request: $summary")
                showIncomingNotification(appCtx, summary)
            }
            ACTION_TRANSFER_PROGRESS -> {
                val stage = intent.getStringExtra("stage")?.lowercase() ?: "hide"
                val sender = intent.getStringExtra("sender")?.takeIf { it.isNotBlank() } ?: "Unknown"
                val file = intent.getStringExtra("file")?.takeIf { it.isNotBlank() } ?: "file"
                val progress = intent.getIntExtra("progress", -1)
                val detail = intent.getStringExtra("detail").orEmpty()
                Log.i(TAG, "Transfer progress: stage=$stage sender=$sender file=$file pct=$progress detail=$detail")
                when (stage) {
                    "transfer" -> showTransferNotification(appCtx, sender, file, progress, detail, done = false)
                    "done" -> showTransferNotification(appCtx, sender, file, 100, detail, done = true)
                    else -> NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID_PROGRESS)
                }
            }
            ACTION_ACCEPT_REQUEST -> {
                Log.i(TAG, "User tapped Accept on incoming AirDrop notification")
                val pending = goAsync()
                NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = AirDropController.acceptIncoming(appCtx)
                        Log.i(TAG, "acceptIncoming result=$ok")
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_DECLINE_REQUEST -> {
                Log.i(TAG, "User tapped Decline on incoming AirDrop notification")
                val pending = goAsync()
                NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = AirDropController.declineIncoming(appCtx)
                        Log.i(TAG, "declineIncoming result=$ok")
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_CANCEL_TRANSFER -> {
                Log.i(TAG, "User tapped Cancel on transfer notification")
                val pending = goAsync()
                val nm = NotificationManagerCompat.from(appCtx)
                nm.cancel(NOTIF_ID_SEND)
                nm.cancel(NOTIF_ID_PROGRESS)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = AirDropController.cancelTransfer(appCtx)
                        Log.i(TAG, "cancelTransfer result=$ok")
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    private fun showIncomingNotification(context: Context, summary: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val channel = NotificationChannel(
            CHANNEL_INCOMING_ID,
            "Incoming AirDrop Transfers",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Prompts to accept or decline incoming AirDrop transfers in Ask mode"
            enableVibration(true)
            setSound(soundUri, audioAttrs)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "POST_NOTIFICATIONS permission not granted; cannot show incoming request popup")
            return
        }

        val (notifTitle, notifBody) = formatIncomingTitle(summary)

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val acceptIntent = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, AirDropBroadcastReceiver::class.java).setAction(ACTION_ACCEPT_REQUEST),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val declineIntent = PendingIntent.getBroadcast(
            context,
            2,
            Intent(context, AirDropBroadcastReceiver::class.java).setAction(ACTION_DECLINE_REQUEST),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_INCOMING_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle(notifTitle)
            .setContentText(notifBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notifBody))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(false)
            .setAutoCancel(false)
            .setContentIntent(openIntent)
            .addAction(0, "Decline", declineIntent)
            .addAction(0, "Accept", acceptIntent)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIF_ID, notif)
    }

    private fun showTransferNotification(
        context: Context,
        sender: String,
        file: String,
        progress: Int,
        detail: String,
        done: Boolean,
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_TRANSFER_ID,
            "AirDrop Transfer Progress",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Live transfer progress for incoming and outgoing AirDrop files"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (done) "Received $file from $sender" else "Receiving $file"
        val body = if (done) {
            detail.ifBlank { "Saved to Downloads" }
        } else {
            detail.ifBlank { "From $sender" }
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_TRANSFER_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(!done)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (done) {
            builder.setProgress(0, 0, false).setAutoCancel(true)
        } else {
            val cancelIntent = PendingIntent.getBroadcast(
                context,
                3,
                Intent(context, AirDropBroadcastReceiver::class.java).setAction(ACTION_CANCEL_TRANSFER),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setProgress(100, progress.coerceIn(0, 100), progress < 0)
                .addAction(0, "Cancel", cancelIntent)
        }

        NotificationManagerCompat.from(context).notify(NOTIF_ID_PROGRESS, builder.build())
    }

    private fun formatIncomingTitle(summary: String): Pair<String, String> {
        val (sender, file) = formatIncomingParts(summary)
        return if (sender == "Unknown") "Incoming AirDrop" to file else "$sender wants to share" to file
    }

    private fun formatIncomingParts(summary: String): Pair<String, String> {
        val wantsToSend = Regex("""^"([^"]+)"\s+(?:\([^)]+\)\s+)?wants?\s+to\s+send:\s*(.+)$""", RegexOption.IGNORE_CASE)
        val wantsTo = Regex("""^(.+?)\s+wants?\s+to\s+share\s+(.+)$""", RegexOption.IGNORE_CASE)
        val fromColon = Regex("""^[Ii]ncoming\s+from\s+(.+?):\s+(.+)$""")
        val fileFrom = Regex("""^(.+?)\s+from\s+(.+)$""", RegexOption.IGNORE_CASE)

        wantsToSend.find(summary)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        wantsTo.find(summary)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        fromColon.find(summary)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        fileFrom.find(summary)?.let { m ->
            return m.groupValues[2].trim() to m.groupValues[1].trim()
        }
        return "Unknown" to summary
    }
}
