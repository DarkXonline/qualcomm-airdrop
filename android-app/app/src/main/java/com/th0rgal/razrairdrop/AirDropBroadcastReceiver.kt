package com.th0rgal.razrairdrop

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class AirDropBroadcastReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_STATE_CHANGED = "com.th0rgal.razrairdrop.ACTION_STATE_CHANGED"
        const val ACTION_INCOMING_REQUEST = "com.th0rgal.razrairdrop.ACTION_INCOMING_REQUEST"
        const val ACTION_ACCEPT_REQUEST = "com.th0rgal.razrairdrop.ACTION_ACCEPT_REQUEST"
        const val ACTION_DECLINE_REQUEST = "com.th0rgal.razrairdrop.ACTION_DECLINE_REQUEST"
        private const val CHANNEL_ID = "airdrop_incoming"
        private const val NOTIF_ID = 8771
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_STATE_CHANGED -> {
                val cached = AirDropController.readCachedState()
                if (cached != null) {
                    AirDropBleWake.setDiscoverableActive(context.applicationContext, cached.discoverable)
                } else {
                    val pending = goAsync()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            val state = AirDropController.getStatus()
                            AirDropBleWake.setDiscoverableActive(context.applicationContext, state.discoverable)
                        } finally {
                            pending.finish()
                        }
                    }
                }
                AirDropController.requestTileSync(context)
            }
            ACTION_INCOMING_REQUEST -> {
                val summary = intent.getStringExtra("summary")
                    ?.takeIf { it.isNotBlank() }
                    ?: "Incoming AirDrop transfer"
                showIncomingNotification(context, summary)
                AirDropController.requestTileSync(context)
            }
            ACTION_ACCEPT_REQUEST -> {
                val pending = goAsync()
                NotificationManagerCompat.from(context).cancel(NOTIF_ID)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        AirDropController.acceptIncoming(context)
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_DECLINE_REQUEST -> {
                val pending = goAsync()
                NotificationManagerCompat.from(context).cancel(NOTIF_ID)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        AirDropController.declineIncoming(context)
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    private fun showIncomingNotification(context: Context, summary: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Incoming AirDrop Transfers",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Prompts to accept or decline incoming AirDrop transfers in Ask mode"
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
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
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

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle("AirDrop Transfer Request")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .addAction(0, "Accept", acceptIntent)
            .addAction(0, "Decline", declineIntent)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIF_ID, notif)
    }
}
