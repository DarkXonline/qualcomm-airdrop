package com.th0rgal.razrairdrop

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * AirDrop live activity, rendered as a Xiaomi HyperOS "Super Island" / focus
 * notification when the system supports it (miui.focus.param protocol), and as a
 * regular Android heads-up / progress notification everywhere else.
 *
 * Replaces the old custom SYSTEM_ALERT_WINDOW overlay pill.
 */
object AirDropIsland {
    private const val TAG = "AirDropIsland"

    const val CHANNEL_ASK = "airdrop_incoming"        // heads-up + sound
    const val CHANNEL_LIVE = "airdrop_live"           // silent live activity (progress / done)
    const val CHANNEL_QUIET = "airdrop_quiet"         // auto-accept results: no popup, no island
    const val NOTIF_RECEIVE = 8771
    const val NOTIF_SEND = 8772
    const val NOTIF_QUIET = 8773
    const val EXTRA_OPEN_HISTORY = "open_history"

    private const val PIC_APP = "miui.focus.pic_app"
    private const val ACT_ACCEPT = "miui.focus.action_accept"
    private const val ACT_DECLINE = "miui.focus.action_decline"
    private const val ACT_CANCEL_RECEIVE = "miui.focus.action_cancel_receive"
    private const val ACT_CANCEL_SEND = "miui.focus.action_cancel_send"

    private const val COLOR_BLUE = "#0A84FF"
    private const val COLOR_GREEN = "#34C759"
    private const val COLOR_RED = "#FF453A"
    private const val COLOR_TRACK = "#3A3A3C"
    private const val COLOR_CANCEL_BG = "#00000000"

    enum class Stage { NONE, ASK, TRANSFER, DONE }

    @Volatile var receiveStage: Stage = Stage.NONE
        private set
    @Volatile private var lastSender: String = ""
    @Volatile private var lastFile: String = ""
    @Volatile private var lastReceiveUpdate: Long = 0L

    @Volatile private var cachedIcon: Icon? = null
    @Volatile private var cachedCancelRingKey: String = ""
    @Volatile private var cachedCancelRingIcon: Icon? = null

    data class Incoming(val sender: String, val device: String, val files: String)

    // ── Parsing ─────────────────────────────────────────────────────────────

    /**
     * owly prints offers as:  `"Alex" ("iPhone") wants to send:` followed by file lines;
     * airdropd joins them into one summary: `<header> <file1>, <file2> (+N more)`.
     */
    fun parseSummary(summary: String): Incoming {
        val s = summary.trim()
        val m = Regex("""^(.*?)\s+wants?\s+to\s+(?:send|share):?\s*(.*)$""", RegexOption.IGNORE_CASE).find(s)
        if (m != null) {
            val header = m.groupValues[1].trim()
            val files = m.groupValues[2].trim()
            val hm = Regex("""^"?(.*?)"?\s*\(\s*"?(.*?)"?\s*\)$""").find(header)
            return if (hm != null) {
                Incoming(clean(hm.groupValues[1]), clean(hm.groupValues[2]), files)
            } else {
                Incoming(clean(header), "", files)
            }
        }
        return Incoming("Someone nearby", "", s.ifBlank { "Incoming AirDrop" })
    }

    private fun clean(v: String) = v.trim().trim('"').trim()

    private fun senderLabel(sender: String, device: String = "") =
        when {
            sender.isBlank() || sender.equals("unknown", true) -> device.ifBlank { "Someone nearby" }
            device.isBlank() -> sender
            else -> "$sender ($device)"
        }

    // ── Capability detection ────────────────────────────────────────────────

    fun isXiaomi(): Boolean =
        Build.MANUFACTURER.equals("Xiaomi", true) || Build.BRAND.equals("Xiaomi", true) ||
            Build.BRAND.equals("Redmi", true) || Build.BRAND.equals("POCO", true)

    /** HyperOS focus protocol version advertised by SystemUI (0 = not available). */
    fun focusProtocol(context: Context): Int =
        runCatching { Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0) }.getOrDefault(0)

    fun canShowFocus(context: Context): Boolean = runCatching {
        val b = context.contentResolver.call(
            Uri.parse("content://miui.statusbar.notification.public"),
            "canShowFocus", null,
            Bundle().apply { putString("package", context.packageName) },
        )
        b?.getBoolean("canShowFocus", false) ?: false
    }.getOrDefault(false)

    @SuppressLint("PrivateApi")
    fun islandFeature(): Boolean = runCatching {
        val m = Class.forName("android.os.SystemProperties")
            .getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
        m.invoke(null, "persist.sys.feature.island", false) as Boolean
    }.getOrDefault(false)

    /** Human-readable status for the settings screen. */
    fun focusStatus(context: Context): Pair<Boolean, String> {
        if (!isXiaomi()) return false to "Not a Xiaomi device – using standard notifications"
        val proto = focusProtocol(context)
        val allowed = canShowFocus(context)
        val island = islandFeature()
        return when {
            allowed && (island || proto > 0) -> true to "Super Island active (focus protocol v$proto)"
            proto > 0 || island -> false to "HyperOS blocks focus notifications for this app – allow them in HyperCeiler / focus whitelist; standard notifications are used meanwhile"
            else -> false to "Focus notifications not available – using standard notifications"
        }
    }

    // ── Channels / helpers ──────────────────────────────────────────────────

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ASK) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ASK, "Incoming AirDrop requests", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Accept or decline incoming AirDrop transfers"
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_QUIET) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_QUIET, "Auto-accepted AirDrops", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Silent summary of files received in Auto-accept mode"
                    setShowBadge(false)
                }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_LIVE) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_LIVE, "AirDrop transfers", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Live AirDrop transfer progress (Super Island)"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
    }

    private fun canPost(context: Context) =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun appIcon(context: Context): Icon {
        cachedIcon?.let { return it }
        val icon = runCatching {
            val d = context.packageManager.getApplicationIcon(context.packageName)
            val size = 128
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            d.setBounds(0, 0, size, size)
            d.draw(c)
            Icon.createWithBitmap(bmp)
        }.getOrElse { Icon.createWithResource(context, R.drawable.ic_qs_airdrop) }
        cachedIcon = icon
        return icon
    }

    /**
     * Mi Share-style circular progress ring (12 o'clock clockwise, dark gray track,
     * blue progress arc with rounded caps) wrapping a sleek white X cancel icon.
     */
    private fun cancelRingIcon(progress: Int?, accentHex: String): Icon {
        val pVal = progress?.coerceIn(0, 100)
        val cacheKey = "${pVal ?: -1}:$accentHex"
        if (cacheKey == cachedCancelRingKey) {
            cachedCancelRingIcon?.let { return it }
        }
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f

        // Subtle dark circular fill inside the ring (matches Mi Share card button)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#141416")
            style = Paint.Style.FILL
        }
        c.drawCircle(cx, cy, 58f, fillPaint)

        // Track ring
        val strokeW = 9f
        val inset = 9f
        val oval = RectF(inset, inset, size - inset, size - inset)
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(COLOR_TRACK)
            style = Paint.Style.STROKE
            strokeWidth = strokeW
        }
        c.drawOval(oval, trackPaint)

        // Active progress arc starting at 12 o'clock (-90 deg) going clockwise
        if (pVal != null && pVal > 0) {
            val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = runCatching { Color.parseColor(accentHex) }.getOrDefault(Color.parseColor(COLOR_BLUE))
                style = Paint.Style.STROKE
                strokeWidth = strokeW
                strokeCap = Paint.Cap.ROUND
            }
            c.drawArc(oval, -90f, pVal * 3.6f, false, arcPaint)
        }

        // Crisp white X centered inside the ring
        val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 8.5f
            strokeCap = Paint.Cap.ROUND
        }
        val half = 17.5f
        c.drawLine(cx - half, cy - half, cx + half, cy + half, xPaint)
        c.drawLine(cx + half, cy - half, cx - half, cy + half, xPaint)

        val icon = Icon.createWithBitmap(bmp)
        cachedCancelRingKey = cacheKey
        cachedCancelRingIcon = icon
        return icon
    }

    private fun openAppIntent(context: Context, history: Boolean = false): PendingIntent =
        PendingIntent.getActivity(
            context, if (history) 11 else 10,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_HISTORY, history),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** Peer names come in several shapes: `"Name" ("iPhone")`, `c2cb9202de25 "Name"`, plain. */
    fun cleanPeer(raw: String?): String {
        var v = raw?.trim().orEmpty()
        Regex("""^[0-9a-fA-F]{12}\s+"(.*)"$""").find(v)?.let { v = it.groupValues[1] }
        return cleanSender(v)
    }

    private fun broadcastIntent(context: Context, action: String, req: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, req,
            Intent(context, AirDropBroadcastReceiver::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private data class FocusButton(val key: String, val title: String, val bg: String, val intent: PendingIntent)
    private data class CancelRingAction(val key: String, val intent: PendingIntent, val progress: Int?, val accent: String = COLOR_BLUE)

    /**
     * Build the miui.focus.param JSON (param_v2).
     *
     * The island itself is kept deliberately small: the app icon, plus either a
     * progress ring ([ring], 0..100) or a very short label ([islandLabel], e.g.
     * "4.2 MB"). File names only ever appear in the expanded notification card.
     */
    private fun focusJson(
        context: Context,
        business: String,
        ticker: String,
        title: String,
        content: String,
        ring: Int? = null,
        islandLabel: String? = null,
        accent: String,
        buttons: List<FocusButton> = emptyList(),
        cancelAction: CancelRingAction? = null,
        firstFloat: Boolean = false,
        enableFloat: Boolean = false,
    ): String {
        val proto = focusProtocol(context).let { if (it in 1..3) it else 3 }
        val pic = JSONObject().put("type", 1).put("pic", PIC_APP)
        fun ringJson(p: Int) = JSONObject()
            .put("progress", p.coerceIn(0, 100)).put("colorReach", accent)
            .put("colorUnReach", COLOR_TRACK).put("isCCW", false)

        val chat = JSONObject()
            .put("type", 1)
            .put("title", title)
            .put("content", content)
            .put("picProfile", PIC_APP)

        val small = if (ring != null) {
            JSONObject().put("combinePicInfo", JSONObject().put("picInfo", pic).put("progressInfo", ringJson(ring)))
        } else {
            JSONObject().put("picInfo", pic)
        }
        val big = JSONObject().put("imageTextInfoLeft", JSONObject().put("type", 1).put("picInfo", pic))
        when {
            ring != null -> big.put("progressTextInfo", JSONObject().put("progressInfo", ringJson(ring)))
            !islandLabel.isNullOrBlank() -> big.put(
                "textInfo",
                JSONObject().put("title", islandLabel.take(12)).put("showHighlightColor", false).put("narrowFont", true),
            )
        }

        val island = JSONObject()
            .put("islandProperty", 1)
            .put("islandPriority", 2)
            .put("islandOrder", false)
            .put("dismissIsland", false)
            .put("maxSize", false)
            .put("needCloseAnimation", true)
            .put("highlightColor", accent)
            .put("smallIslandArea", small)
            .put("bigIslandArea", big)

        val v2 = JSONObject()
            .put("protocol", proto)
            .put("business", business)
            .put("updatable", true)
            .put("ticker", ticker)
            .put("enableFloat", enableFloat)
            .put("isShowNotification", true)
            .put("islandFirstFloat", firstFloat)
            .put("chatInfo", chat)
            .put("param_island", island)

        if (cancelAction != null) {
            // Standard type=0 icon action referencing Notification.Action in miui.focus.actions.
            // Omit actionIntent so HyperOS invokes the PendingIntent on the registered Action directly,
            // and render the Mi Share-style 12-o'clock progress ring + X in the Action's Bitmap Icon.
            val actObj = JSONObject()
                .put("type", 0)
                .put("action", cancelAction.key)
                .put("actionIntentType", 2)
                .put("actionBgColor", COLOR_CANCEL_BG)
                .put("actionBgColorDark", COLOR_CANCEL_BG)
            v2.put("actions", JSONArray().put(actObj))
        } else if (ring != null) {
            v2.put("progressInfo", JSONObject().put("progress", ring.coerceIn(0, 100)).put("colorProgress", accent).put("colorProgressEnd", accent))
        }
        if (buttons.isNotEmpty()) {
            val arr = JSONArray()
            buttons.forEach { b ->
                arr.put(
                    JSONObject()
                        .put("type", 1)
                        .put("actionTitle", b.title)
                        .put("actionBgColor", b.bg)
                        .put("actionBgColorDark", b.bg)
                        .put("actionTitleColor", "#FFFFFF")
                        .put("actionTitleColorDark", "#FFFFFF")
                        .put("actionIntentType", 2)
                        .put("actionIntent", b.key)
                        .put("action", b.key),
                )
            }
            v2.put("textButton", arr)
        }
        return JSONObject().put("param_v2", v2).put("isShowNotification", true).toString()
    }

    /** `"Alex's iPhone" ("iPhone")` -> `Alex's iPhone`. */
    fun cleanSender(raw: String?): String {
        val v = raw?.trim().orEmpty()
        if (v.isBlank()) return ""
        Regex("""^"?(.*?)"?\s*\(\s*"?(.*?)"?\s*\)$""").find(v)?.let { return clean(it.groupValues[1]) }
        return clean(v)
    }

    private fun shortName(name: String): String =
        name.substringBefore(' ').ifBlank { name }.let { if (it.length > 10) it.take(9) + "\u2026" else it }

    private fun focusExtras(context: Context, buttons: List<FocusButton>, cancelAction: CancelRingAction? = null): Bundle {
        val pics = Bundle().apply {
            putParcelable(PIC_APP, appIcon(context))
        }
        val acts = Bundle()
        buttons.forEach { b ->
            acts.putParcelable(b.key, Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_qs_airdrop), b.title, b.intent).build())
        }
        if (cancelAction != null) {
            val icon = cancelRingIcon(cancelAction.progress, cancelAction.accent)
            acts.putParcelable(cancelAction.key, Notification.Action.Builder(icon, null, cancelAction.intent).build())
        }
        return Bundle().apply {
            putBundle("miui.focus.pics", pics)
            putBundle("miui.focus.actions", acts)
        }
    }

    private fun finish(
        builder: NotificationCompat.Builder,
        context: Context,
        json: String,
        buttons: List<FocusButton>,
        cancelAction: CancelRingAction? = null,
    ): Notification {
        builder.addExtras(focusExtras(context, buttons, cancelAction))
        val n = builder.build()
        n.extras.putString("miui.focus.param", json)
        return n
    }

    private fun post(context: Context, id: Int, n: Notification) {
        if (!canPost(context)) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted")
            return
        }
        runCatching { NotificationManagerCompat.from(context).notify(id, n) }
            .onFailure { Log.w(TAG, "notify failed: ${it.message}") }
    }

    // ── Receiving ───────────────────────────────────────────────────────────

    fun showAsk(context: Context, incoming: Incoming) {
        ensureChannels(context)
        val who = senderLabel(incoming.sender, incoming.device)
        val files = incoming.files.ifBlank { "a file" }
        lastSender = senderLabel(incoming.sender)
        lastFile = incoming.files
        val buttons = listOf(
            FocusButton(ACT_DECLINE, "Decline", COLOR_RED, broadcastIntent(context, AirDropBroadcastReceiver.ACTION_DECLINE_REQUEST, 2)),
            FocusButton(ACT_ACCEPT, "Accept", COLOR_BLUE, broadcastIntent(context, AirDropBroadcastReceiver.ACTION_ACCEPT_REQUEST, 1)),
        )
        val b = NotificationCompat.Builder(context, CHANNEL_ASK)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle("AirDrop from $who")
            .setContentText(files)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$who would like to share $files"))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setTimeoutAfter(120_000)
            .setContentIntent(openAppIntent(context))
            .addAction(0, "Decline", buttons[0].intent)
            .addAction(0, "Accept", buttons[1].intent)
        val json = focusJson(
            context, business = "airdrop_receive", ticker = "AirDrop from ${senderLabel(incoming.sender)}",
            title = who, content = "wants to share $files",
            islandLabel = shortName(senderLabel(incoming.sender)),
            accent = COLOR_BLUE, buttons = buttons, firstFloat = true, enableFloat = true,
        )
        receiveStage = Stage.ASK
        lastReceiveUpdate = System.currentTimeMillis()
        post(context, NOTIF_RECEIVE, finish(b, context, json, buttons))
    }

    fun showReceiving(context: Context, sender: String?, file: String?, progress: Int, detail: String) {
        ensureChannels(context)
        val who = cleanSender(sender).takeIf { it.isNotBlank() && !it.equals("unknown", true) } ?: lastSender.ifBlank { "Someone nearby" }
        lastSender = who
        file?.let { if (it.isNotBlank() && it != "file") lastFile = it }
        val known = progress in 0..100
        val text = when {
            known && detail.isNotBlank() -> "$progress% \u00b7 $detail"
            known -> "$progress%"
            detail.isNotBlank() && detail != "0 B" -> "$detail received"
            else -> "Receiving\u2026"
        }
        val cancelIntent = broadcastIntent(context, AirDropBroadcastReceiver.ACTION_CANCEL_RECEIVE, 3)
        val cancelAction = CancelRingAction(ACT_CANCEL_RECEIVE, cancelIntent, if (known) progress else null)
        val b = NotificationCompat.Builder(context, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle("Receiving from $who")
            .setContentText(text)
            .setProgress(100, if (known) progress else 0, !known)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            // Each update re-arms this; if updates stop (daemon gone) the card clears itself.
            .setTimeoutAfter(120_000)
            .setContentIntent(openAppIntent(context, history = true))
            .addAction(0, "Cancel", cancelIntent)
        val counter = detail.takeIf { it.isNotBlank() && it != "0 B" }
        val json = focusJson(
            context, business = "airdrop_receive", ticker = "Receiving from $who",
            title = "Receiving from $who", content = text,
            ring = if (known) progress else null,
            islandLabel = if (known) null else counter,
            accent = COLOR_BLUE,
            cancelAction = cancelAction,
        )
        receiveStage = Stage.TRANSFER
        lastReceiveUpdate = System.currentTimeMillis()
        post(context, NOTIF_RECEIVE, finish(b, context, json, emptyList(), cancelAction))
    }

    fun showReceived(context: Context, sender: String?, file: String?, ok: Boolean, detail: String = "") {
        ensureChannels(context)
        val who = cleanSender(sender).takeIf { it.isNotBlank() && !it.equals("unknown", true) } ?: lastSender.ifBlank { "Someone nearby" }
        val title = if (ok) "Received from $who" else "AirDrop from $who failed"
        val text = if (ok) "Saved to Downloads/AirDrop" else detail.ifBlank { "Transfer did not complete" }
        val b = NotificationCompat.Builder(context, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setTimeoutAfter(6_000)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context, history = true))
        val json = focusJson(
            context, business = "airdrop_receive", ticker = title,
            title = title, content = text,
            ring = if (ok) 100 else null, islandLabel = if (ok) null else "Failed",
            accent = if (ok) COLOR_GREEN else COLOR_RED,
        )
        receiveStage = Stage.DONE
        lastReceiveUpdate = System.currentTimeMillis()
        post(context, NOTIF_RECEIVE, finish(b, context, json, emptyList()))
    }

    fun hideReceive(context: Context) {
        receiveStage = Stage.NONE
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIF_RECEIVE) }
    }

    fun hideSend(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIF_SEND) }
    }

    /** Millis since the receive live activity was last updated. */
    fun receiveIdleMs(): Long = System.currentTimeMillis() - lastReceiveUpdate

    // ── Sending (used by AirDropTransferService as its foreground notification) ──

    fun buildSending(context: Context, peerName: String, what: String, progress: Int = -1, detail: String = ""): Notification {
        ensureChannels(context)
        val who = cleanPeer(peerName).ifBlank { "device" }
        val known = progress in 0..100
        val text = when {
            known && detail.isNotBlank() -> "$progress% \u00b7 $detail"
            known -> "$progress%"
            detail.isNotBlank() -> detail
            else -> what
        }
        val cancelIntent = broadcastIntent(context, AirDropBroadcastReceiver.ACTION_CANCEL_SEND, 4)
        val cancelAction = CancelRingAction(ACT_CANCEL_SEND, cancelIntent, if (known) progress else null)
        val b = NotificationCompat.Builder(context, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle("Sending to $who")
            .setContentText(text)
            .setProgress(100, if (known) progress else 0, !known)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent(context, history = true))
            .addAction(0, "Cancel", cancelIntent)
        val json = focusJson(
            context, business = "airdrop_send", ticker = "Sending to $who",
            title = "Sending to $who", content = text,
            ring = if (known) progress else null,
            islandLabel = if (known) null else "Sending",
            accent = COLOR_BLUE,
            cancelAction = cancelAction,
        )
        return finish(b, context, json, emptyList(), cancelAction)
    }

    /** Live update of the outgoing transfer (driven by owly's tx_status via airdropd). */
    fun updateSending(context: Context, peerName: String, what: String, progress: Int, detail: String) {
        post(context, NOTIF_SEND, buildSending(context, peerName, what, progress, detail))
    }

    /** Auto-accept mode: a silent shade entry only (no heads-up, no island). */
    fun showQuietReceived(context: Context, sender: String?, count: Int, ok: Boolean, detail: String = "") {
        ensureChannels(context)
        val who = cleanSender(sender).ifBlank { "Someone nearby" }
        val title = if (ok) "Received ${if (count > 1) "$count items" else "a file"} from $who" else "AirDrop from $who failed"
        val n = NotificationCompat.Builder(context, CHANNEL_QUIET)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle(title)
            .setContentText(if (ok) "Saved to Downloads/AirDrop" else detail.ifBlank { "Transfer did not complete" })
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, history = true))
            .build()
        receiveStage = Stage.NONE
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIF_RECEIVE) }
        post(context, NOTIF_QUIET, n)
    }

    fun showSent(context: Context, peerNameRaw: String, ok: Boolean, message: String) {
        ensureChannels(context)
        val peerName = cleanPeer(peerNameRaw).ifBlank { "device" }
        val title = if (ok) "Sent to $peerName" else "Couldn't send to $peerName"
        val text = if (ok) "Delivered via AirDrop" else message.take(120)
        val b = NotificationCompat.Builder(context, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setTimeoutAfter(if (ok) 6_000 else 30_000)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context, history = true))
        val json = focusJson(
            context, business = "airdrop_send", ticker = title,
            title = title, content = text,
            ring = if (ok) 100 else null, islandLabel = if (ok) null else "Failed",
            accent = if (ok) COLOR_GREEN else COLOR_RED,
        )
        post(context, NOTIF_SEND, finish(b, context, json, emptyList()))
    }
}
