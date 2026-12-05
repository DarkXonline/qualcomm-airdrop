package com.th0rgal.razrairdrop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * Receives state / incoming-request / transfer-progress events from the root
 * airdropd daemon (sent with `am broadcast` as root) and the Accept / Decline
 * actions from our own notifications.
 *
 * The receiver is protected by a signature-level permission, so other apps can
 * not spoof "accept" or fake transfer events.
 */
class AirDropBroadcastReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AirDropReceiver"
        const val ACTION_STATE_CHANGED = "com.th0rgal.razrairdrop.ACTION_STATE_CHANGED"
        const val ACTION_INCOMING_REQUEST = "com.th0rgal.razrairdrop.ACTION_INCOMING_REQUEST"
        const val ACTION_ACCEPT_REQUEST = "com.th0rgal.razrairdrop.ACTION_ACCEPT_REQUEST"
        const val ACTION_DECLINE_REQUEST = "com.th0rgal.razrairdrop.ACTION_DECLINE_REQUEST"
        const val ACTION_CANCEL_RECEIVE = "com.th0rgal.razrairdrop.ACTION_CANCEL_RECEIVE"
        const val ACTION_CANCEL_SEND = "com.th0rgal.razrairdrop.ACTION_CANCEL_SEND"
        const val ACTION_DEMO_ISLAND = "com.th0rgal.razrairdrop.ACTION_DEMO_ISLAND"
        /** Receive progress from airdropd (stage=transfer|done|failed|withdrawn|declined|cancelled|hide). */
        const val ACTION_TRANSFER_PROGRESS = "com.th0rgal.razrairdrop.ACTION_TRANSFER_PROGRESS"
        /** Send progress from airdropd (stage=preparing|asking|sending|done|declined|cancelled|failed). */
        const val ACTION_SEND_PROGRESS = "com.th0rgal.razrairdrop.ACTION_SEND_PROGRESS"

        @Volatile private var cancelledReceiveId: String? = null
        @Volatile private var receiveCancelGraceUntil: Long = 0L

        /** Immediately cancel any active incoming transfer and mark its History entry cancelled. */
        fun cancelReceiveNow(context: Context, entryId: String? = null) {
            val appCtx = context.applicationContext
            AirDropController.attach(appCtx)
            val targetId = entryId ?: HistoryStore.latestActiveIncoming(appCtx)?.id
            cancelledReceiveId = targetId
            receiveCancelGraceUntil = System.currentTimeMillis() + 3_000L
            if (targetId != null) {
                HistoryStore.markCancelled(appCtx, targetId)
            }
            AirDropIsland.hideReceive(appCtx)
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { AirDropController.cancelReceive(appCtx) }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        AirDropController.attach(appCtx)
        when (intent.action) {
            ACTION_STATE_CHANGED -> {
                val json = intent.getStringExtra("state")
                val state = json?.let { AirDropController.cacheStateJson(it) }
                if (state != null) {
                    onState(appCtx, state)
                } else {
                    val pending = goAsync()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            onState(appCtx, AirDropController.getStatus())
                        } finally {
                            pending.finish()
                        }
                    }
                }
                AirDropController.requestTileSync(appCtx)
            }

            ACTION_INCOMING_REQUEST -> {
                val summary = intent.getStringExtra("summary")?.takeIf { it.isNotBlank() } ?: "Incoming AirDrop transfer"
                Log.i(TAG, "Incoming AirDrop request: $summary")
                AirDropIsland.showAsk(appCtx, AirDropIsland.parseSummary(summary))
                AirDropController.requestTileSync(appCtx)
            }

            ACTION_TRANSFER_PROGRESS -> onReceiveProgress(appCtx, intent)

            ACTION_SEND_PROGRESS -> onSendProgress(appCtx, intent)

            ACTION_DEMO_ISLAND -> {
                val p = intent.getIntExtra("progress", 42)
                val d = intent.getStringExtra("detail").orEmpty()
                when (intent.getStringExtra("stage")?.lowercase()) {
                    "ask" -> AirDropIsland.showAsk(appCtx, AirDropIsland.parseSummary("\"Thomas\" (\"iPhone\") wants to send: photo.jpg"))
                    "transfer" -> AirDropIsland.showReceiving(appCtx, "Thomas", "photo.jpg", p, d.ifBlank { "47 MB / 111 MB" })
                    "send" -> AirDropIsland.updateSending(appCtx, "iPhone", "video.mov", p, d.ifBlank { "47 MB / 111 MB" })
                    "done" -> AirDropIsland.showReceived(appCtx, "Thomas", "photo.jpg", ok = true)
                    "hide_send" -> AirDropIsland.hideSend(appCtx)
                    else -> {
                        AirDropIsland.hideReceive(appCtx)
                        AirDropIsland.hideSend(appCtx)
                    }
                }
            }

            ACTION_ACCEPT_REQUEST -> {
                Log.i(TAG, "User accepted incoming AirDrop")
                // Flip the live activity to "receiving" immediately; airdropd then drives progress -> done.
                AirDropIsland.showReceiving(appCtx, null, null, -1, "")
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = AirDropController.acceptIncoming(appCtx)
                        if (!ok) AirDropIsland.showReceived(appCtx, null, null, ok = false, detail = "The request is no longer available")
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_DECLINE_REQUEST -> {
                Log.i(TAG, "User declined incoming AirDrop")
                AirDropIsland.hideReceive(appCtx)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        AirDropController.declineIncoming(appCtx)
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_CANCEL_RECEIVE -> {
                Log.i(TAG, "User cancelled incoming AirDrop")
                val targetId = HistoryStore.latestActiveIncoming(appCtx)?.id
                cancelledReceiveId = targetId
                receiveCancelGraceUntil = System.currentTimeMillis() + 3_000L
                if (targetId != null) {
                    HistoryStore.markCancelled(appCtx, targetId)
                }
                AirDropIsland.hideReceive(appCtx)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        AirDropController.cancelReceive(appCtx)
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_CANCEL_SEND -> {
                Log.i(TAG, "User cancelled outgoing AirDrop")
                AirDropTransferService.requestCancel(appCtx, runCtlAsync = false)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        AirDropController.cancelSend()
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    // ── Receiving ──────────────────────────────────────────────────────────────

    private fun onReceiveProgress(ctx: Context, intent: Intent) {
        val stage = intent.getStringExtra("stage")?.lowercase() ?: "hide"
        val sender = AirDropIsland.cleanSender(intent.getStringExtra("sender"))
        val file = intent.getStringExtra("file").orEmpty()
        val progress = intent.getIntExtra("progress", -1)
        val detail = intent.getStringExtra("detail").orEmpty()
        val bytes = intent.getLongExtra("bytes", 0L)
        val total = intent.getLongExtra("total", 0L)
        val auto = intent.getStringExtra("mode") == "auto"
        val token = intent.getStringExtra("token").orEmpty().ifBlank { "rx-${System.currentTimeMillis() / 60_000}" }
        val id = "in-$token"
        Log.i(TAG, "Receive: stage=$stage sender=$sender file=$file pct=$progress bytes=$bytes/$total auto=$auto")

        fun create() = HistoryEntry(id = id, incoming = true, peer = sender.ifBlank { "Someone nearby" }, title = file.ifBlank { "File" })

        val suppressedByCancel =
            (cancelledReceiveId != null && id == cancelledReceiveId) ||
                (cancelledReceiveId == null && System.currentTimeMillis() < receiveCancelGraceUntil)

        when (stage) {
            "transfer" -> {
                if (suppressedByCancel) return
                HistoryStore.upsert(ctx, id, ::create) {
                    it.copy(status = HistoryEntry.Status.ACTIVE, progress = progress, bytes = bytes, total = total, detail = detail)
                }
                // Same live island + progress in Ask and Auto-accept mode.
                AirDropIsland.showReceiving(ctx, sender, file, progress, detail)
            }
            "done" -> {
                val paths = intent.getStringExtra("paths").orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
                val files = paths.map { p -> HistoryFile(File(p).name, p, runCatching { File(p).length() }.getOrDefault(0L)) }
                HistoryStore.upsert(ctx, id, ::create) {
                    it.copy(
                        status = HistoryEntry.Status.DONE, progress = 100,
                        files = files.ifEmpty { it.files },
                        title = files.firstOrNull()?.name ?: it.title,
                        bytes = maxOf(bytes, it.bytes), total = maxOf(bytes, it.total), detail = "",
                    )
                }
                AirDropIsland.showReceived(ctx, sender, file, ok = true)
                if (MotionPhotoConverter.mightContainLivePhoto(ctx, paths, id)) {
                    val pending = goAsync()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            val res = MotionPhotoConverter.convertReceived(ctx, paths, id)
                            if (res != null && res.convertedFiles.isNotEmpty()) {
                                HistoryStore.upsert(ctx, id, ::create) {
                                    it.copy(
                                        status = HistoryEntry.Status.DONE,
                                        progress = 100,
                                        files = res.convertedFiles,
                                        title = res.convertedFiles.firstOrNull()?.name ?: it.title,
                                        detail = "Motion Photo",
                                    )
                                }
                                res.consumedPartnerId?.let { partnerId ->
                                    HistoryStore.remove(ctx, partnerId)
                                }
                            }
                        } finally {
                            pending.finish()
                        }
                    }
                }
            }
            "failed" -> {
                if (suppressedByCancel) {
                    AirDropIsland.hideReceive(ctx)
                    return
                }
                HistoryStore.upsert(ctx, id, ::create) { it.copy(status = HistoryEntry.Status.FAILED, detail = detail) }
                AirDropIsland.showReceived(ctx, sender, file, ok = false, detail = detail)
            }
            "withdrawn", "declined", "cancelled" -> {
                HistoryStore.get(ctx, id)?.let {
                    HistoryStore.upsert(ctx, id, ::create) { e ->
                        e.copy(status = HistoryEntry.Status.CANCELLED, detail = if (stage == "cancelled") "" else stage)
                    }
                }
                AirDropIsland.hideReceive(ctx)
            }
            else -> AirDropIsland.hideReceive(ctx)
        }
    }

    // ── Sending ────────────────────────────────────────────────────────────────

    private fun onSendProgress(ctx: Context, intent: Intent) {
        val stage = intent.getStringExtra("stage")?.lowercase() ?: return
        val peer = AirDropIsland.cleanPeer(intent.getStringExtra("peer"))
        val file = intent.getStringExtra("file").orEmpty()
        val progress = intent.getIntExtra("progress", -1)
        val detail = intent.getStringExtra("detail").orEmpty()
        val bytes = intent.getLongExtra("bytes", 0L)
        val total = intent.getLongExtra("total", 0L)
        Log.i(TAG, "Send: stage=$stage peer=$peer pct=$progress $bytes/$total")
        if (stage == "cancelled" || AirDropTransferService.cancelRequested) {
            HistoryStore.latestActiveOutgoing(ctx)?.let { HistoryStore.markCancelled(ctx, it.id) }
            AirDropIsland.hideSend(ctx)
            return
        }
        val entry = HistoryStore.latestActiveOutgoing(ctx)
        if (entry != null) {
            HistoryStore.upsert(ctx, entry.id, { entry }) {
                it.copy(
                    peer = peer.ifBlank { it.peer },
                    progress = if (stage == "done") 100 else progress,
                    bytes = bytes, total = total,
                    detail = when (stage) {
                        "preparing" -> "Looking for device…"
                        "asking" -> "Waiting for acceptance…"
                        else -> detail
                    },
                )
            }
        }
        // While the send service runs, keep its foreground notification (and island) live.
        if (AirDropTransferService.isRunning) {
            when (stage) {
                "preparing" -> AirDropIsland.updateSending(ctx, peer, file, -1, "Looking for device…")
                "asking" -> AirDropIsland.updateSending(ctx, peer, file, -1, "Waiting for acceptance…")
                "sending" -> AirDropIsland.updateSending(ctx, peer, file, progress, detail)
                else -> Unit // final state is posted by the service when owly returns
            }
        }
    }

    private fun onState(context: Context, state: AirDropState) {
        AirDropBleWake.setDiscoverableActive(context, state.discoverable)
        when (AirDropIsland.receiveStage) {
            // Request withdrawn / timed out / answered elsewhere -> drop the prompt.
            AirDropIsland.Stage.ASK -> if (state.pendingRequest.isBlank() && AirDropIsland.receiveIdleMs() > 3_000) {
                AirDropIsland.hideReceive(context)
            }
            // AirDrop switched off while a transfer card was still shown.
            AirDropIsland.Stage.TRANSFER -> if (!state.receiveRunning || !state.discoverable) {
                AirDropIsland.hideReceive(context)
            }
            else -> Unit
        }
    }
}
