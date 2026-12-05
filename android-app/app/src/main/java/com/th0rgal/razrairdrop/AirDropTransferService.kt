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
        private const val EXTRA_CONVERT_MOTION_PHOTOS = "convert_motion_photos"

        /** True while an outgoing transfer is in flight (lets progress broadcasts update the island). */
        @Volatile var isRunning: Boolean = false
            private set

        /** True once the user requested cancellation for the current outgoing transfer. */
        @Volatile var cancelRequested: Boolean = false
            private set

        @Volatile private var activeHistoryId: String? = null

        fun requestCancel(context: Context, historyId: String? = null, runCtlAsync: Boolean = true) {
            val appCtx = context.applicationContext
            AirDropController.attach(appCtx)
            cancelRequested = true
            val targetId = historyId ?: activeHistoryId ?: HistoryStore.latestActiveOutgoing(appCtx)?.id
            if (targetId != null) {
                HistoryStore.markCancelled(appCtx, targetId)
            }
            AirDropIsland.hideSend(appCtx)
            if (runCtlAsync) {
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching { AirDropController.cancelSend() }
                }
            }
        }

        fun startSend(
            context: Context,
            peer: AirDropPeer,
            filePaths: List<String>,
            stagingDir: File?,
            convertMotionPhotos: Boolean? = null,
        ) {
            val intent = buildBaseIntent(context, peer, stagingDir).apply {
                putStringArrayListExtra(EXTRA_FILE_PATHS, ArrayList(filePaths))
                if (convertMotionPhotos != null) {
                    putExtra(EXTRA_CONVERT_MOTION_PHOTOS, convertMotionPhotos)
                }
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
        AirDropIsland.ensureChannels(this)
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
        val convertOverride = if (intent.hasExtra(EXTRA_CONVERT_MOTION_PHOTOS)) {
            intent.getBooleanExtra(EXTRA_CONVERT_MOTION_PHOTOS, true)
        } else {
            null
        }

        val displayName = peerName.ifBlank { peerMac ?: peerId }
        val what = when {
            url != null -> url
            filePaths != null && filePaths.size == 1 -> File(filePaths[0]).name
            filePaths != null -> "${filePaths.size} items"
            else -> "AirDrop"
        }
        AirDropController.attach(applicationContext)
        cancelRequested = false
        isRunning = true
        startFg(AirDropIsland.buildSending(this, displayName, what))

        // History entry for this outgoing transfer (progress is filled in by airdropd broadcasts).
        val historyId = "out-${System.currentTimeMillis()}"
        activeHistoryId = historyId
        val sentFiles = filePaths.orEmpty().map { p ->
            val f = File(p)
            HistoryFile(f.name, null, runCatching { f.length() }.getOrDefault(0L))
        }
        HistoryStore.upsert(applicationContext, historyId, {
            HistoryEntry(
                id = historyId, incoming = false,
                peer = AirDropIsland.cleanPeer(displayName).ifBlank { displayName },
                title = sentFiles.firstOrNull()?.name ?: (url ?: "AirDrop"),
                files = sentFiles,
                total = sentFiles.sumOf { it.size },
                detail = "Looking for device…",
            )
        }) { it }

        scope.launch {
            var liveTempDir: File? = null
            val result = try {
                when {
                    cancelRequested -> SendResult(false, "Cancelled")
                    filePaths != null -> {
                        val prep = LivePhotoEncoder.prepareOutgoingPaths(
                            applicationContext,
                            filePaths,
                            convertOverride = convertOverride,
                        )
                        liveTempDir = prep.tempDir
                        if (cancelRequested) {
                            SendResult(false, "Cancelled")
                        } else {
                            if (prep.convertedCount > 0) {
                                AirDropIsland.updateSending(
                                    applicationContext,
                                    displayName,
                                    File(prep.paths.first()).name,
                                    -1,
                                    "Sending Live Photo…",
                                )
                            }
                            AirDropController.sendFiles(peer, prep.paths)
                        }
                    }
                    url != null -> AirDropController.sendUrl(peer, url)
                    else -> SendResult(false, "No payload")
                }
            } finally {
                // Clean up staging & live-photo temp dirs now that transfer is complete
                runCatching { liveTempDir?.deleteRecursively() }
                runCatching { stagingDir?.deleteRecursively() }
                runCatching { AirDropController.releaseRadio() }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            val wasCancelled = cancelRequested
            if (activeHistoryId == historyId) activeHistoryId = null
            isRunning = false
            if (wasCancelled) {
                HistoryStore.upsert(applicationContext, historyId, { HistoryEntry(historyId, false, displayName, what) }) {
                    it.copy(status = HistoryEntry.Status.CANCELLED, detail = "")
                }
                AirDropIsland.hideSend(applicationContext)
            } else {
                HistoryStore.upsert(applicationContext, historyId, { HistoryEntry(historyId, false, displayName, what) }) {
                    it.copy(
                        status = if (result.ok) HistoryEntry.Status.DONE else HistoryEntry.Status.FAILED,
                        progress = if (result.ok) 100 else it.progress,
                        detail = if (result.ok) "" else result.message.take(160),
                    )
                }
                AirDropIsland.showSent(applicationContext, displayName, result.ok, result.message)
            }
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
        scope.cancel()
        job.cancel()
    }

    // ── Notification helpers ──────────────────────────────────────────────────

    private fun startFg(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(AirDropIsland.NOTIF_SEND, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(AirDropIsland.NOTIF_SEND, notif)
        }
    }
}
