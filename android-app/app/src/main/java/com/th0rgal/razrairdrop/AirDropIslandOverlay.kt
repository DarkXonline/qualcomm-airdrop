package com.th0rgal.razrairdrop

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.animation.addListener
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Option A — "Camera Ring + Split Pill" Dynamic Island for AirDrop on the Razr 60 Ultra.
 *
 * Layout (compact):
 *   [ ≋ icon | CAMERA RING | 42% ]
 *                   ↑
 *         circular progress ring drawn
 *         around the actual camera punch-hole
 *
 * States:
 *  HIDDEN   — overlay removed
 *  ASK      — expanded card: sender + filename + ✕ Decline / ✓ Accept buttons
 *  TRANSFER — compact pill with camera ring + left icon + right percentage
 *  DONE     — camera ring goes solid green, percentage becomes ✓; auto-dismisses 2.5 s
 *
 * All drawing is Canvas-based (no Compose) so it works in TYPE_APPLICATION_OVERLAY
 * without an Activity lifecycle. Animations use ValueAnimator.
 */
class AirDropIslandOverlay(private val context: Context) {

    // ── State machine ─────────────────────────────────────────────────────────

    enum class Stage { HIDDEN, ASK, TRANSFER, DONE }

    /**
     * @param progress  0..100 integer percent, or -1 for indeterminate
     * @param detail    human-readable detail string, e.g. "11.2 / 24.9 MB"
     */
    data class IslandData(
        val sender: String = "",
        val fileName: String = "",
        val stage: Stage = Stage.HIDDEN,
        val detail: String = "",       // e.g. "11.2 / 24.9 MB"
        val progress: Int = -1,        // 0..100 or -1 for indeterminate
        var expanded: Boolean = false, // compact/expanded toggle for TRANSFER
    )

    // ── Colours ───────────────────────────────────────────────────────────────

    private val colBlack    = Color.BLACK               // pure OLED #000000
    private val colBlu      = Color.parseColor("#0A84FF") // Apple blue
    private val colGrn      = Color.parseColor("#30D158") // Apple green
    private val colRed      = Color.parseColor("#FF453A") // Apple red
    private val colWhite    = Color.parseColor("#F5F5F7")
    private val colGray     = Color.parseColor("#8E8E93")
    private val colRingBg   = Color.parseColor("#2C2C2E")

    // ── Paints ────────────────────────────────────────────────────────────────

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colBlack }

    private val ringBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colRingBg; style = Paint.Style.STROKE; strokeWidth = dpToPx(2.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val ringFgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colBlu; style = Paint.Style.STROKE; strokeWidth = dpToPx(2.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val ringGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colBlu; style = Paint.Style.STROKE; strokeWidth = dpToPx(5f)
        strokeCap = Paint.Cap.ROUND
        maskFilter = BlurMaskFilter(dpToPx(6f), BlurMaskFilter.Blur.NORMAL)
    }

    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colBlu }

    private val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colWhite
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.MONOSPACE
        isFakeBoldText = true
    }
    private val dotsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colGray
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colGray; textSize = spToPx(11f); textAlign = Paint.Align.CENTER
    }

    // ASK expanded paints
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colWhite; isFakeBoldText = true; textAlign = Paint.Align.LEFT
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colGray; textAlign = Paint.Align.LEFT
    }
    private val btnBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colWhite; isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colGrn; style = Paint.Style.STROKE; strokeWidth = dpToPx(2.5f)
        strokeCap = Paint.Cap.ROUND
    }

    // ── WindowManager ─────────────────────────────────────────────────────────

    private val wm by lazy { context.getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private val handler = Handler(Looper.getMainLooper())
    private var view: IslandView? = null

    // ── Camera punch-hole position ────────────────────────────────────────────

    /**
     * Y-centre of the camera punch-hole in screen coordinates, queried once from
     * DisplayCutout.boundingRects. Falls back to a fixed offset if unavailable.
     */
    private var cameraCentreY: Float = -1f

    private fun queryCameraCentreY(): Float {
        if (cameraCentreY >= 0f) return cameraCentreY
        val insets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.windowInsets
        } else {
            null
        }
        val cutout = insets?.displayCutout
        val rect = cutout?.boundingRectTop
        if (rect != null && !rect.isEmpty) {
            cameraCentreY = rect.exactCenterY()
            Log.d(TAG, "Camera punch-hole centreY=$cameraCentreY from DisplayCutout")
        } else {
            // Razr 60 Ultra typical camera centre is ~40 px into the status bar area
            cameraCentreY = dpToPx(20f)
            Log.d(TAG, "DisplayCutout unavailable; using fallback cameraCentreY=$cameraCentreY")
        }
        return cameraCentreY
    }

    // ── Animation state ───────────────────────────────────────────────────────

    /** 0 = compact, 1 = fully expanded */
    private var expandFraction = 0f
    /** indeterminate arc start angle */
    private var spinAngle = 0f
    private var spinAnimator: ValueAnimator? = null
    private var dismissRunnable: Runnable? = null

    // ── Public API ────────────────────────────────────────────────────────────

    fun show(data: IslandData) {
        handler.post {
            if (!hasOverlayPermission()) {
                Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted; skipping overlay")
                return@post
            }
            if (data.stage == Stage.HIDDEN) { hide(); return@post }

            val targetExpand = if (data.stage == Stage.ASK) 1f else 0f
            if (view == null) {
                attachView(data)
                animateExpand(from = if (data.stage == Stage.ASK) 0f else 1f, to = targetExpand)
            } else {
                view!!.data = data
                animateExpand(from = expandFraction, to = targetExpand)
                view!!.invalidate()
            }

            when (data.stage) {
                Stage.TRANSFER -> if (data.progress < 0) startSpinning() else stopSpinning()
                Stage.DONE     -> { stopSpinning(); scheduleDismiss(2500) }
                else           -> { stopSpinning(); cancelDismiss() }
            }
        }
    }

    fun hide() {
        handler.post {
            cancelDismiss()
            stopSpinning()
            detachView()
        }
    }

    fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(context)

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun attachView(data: IslandData) {
        val v = IslandView(context, data)
        v.onDecline      = { handleDecline() }
        v.onAccept       = { handleAccept(v) }
        v.onToggleExpand = { v.data = v.data.copy(expanded = !v.data.expanded); v.requestLayout(); v.invalidate() }

        // Position pill so its vertical centre aligns with the camera punch-hole centre.
        // The view origin is (gravity=TOP|CENTER_HORIZONTAL) + y offset.
        // We place y = cameraCentreY - PILL_H/2 (the pill's own height is PILL_H).
        val camCY = queryCameraCentreY()
        val pillHalfH = dpToPx(PILL_H_DP) / 2f
        val yOffset = (camCY - pillHalfH).coerceAtLeast(0f).roundToInt()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = yOffset
        }

        // Store the camera centre in view-local coordinates for the ring
        v.cameraCentreYInView = camCY - yOffset

        wm.addView(v, params)
        view = v
    }

    private fun detachView() {
        view?.let { v ->
            runCatching { wm.removeView(v) }
            view = null
        }
    }

    private fun animateExpand(from: Float, to: Float) {
        ValueAnimator.ofFloat(from, to).apply {
            duration = 380
            interpolator = if (to > from) OvershootInterpolator(1.6f) else DecelerateInterpolator()
            addUpdateListener { a ->
                expandFraction = a.animatedValue as Float
                view?.expandFraction = expandFraction
                view?.requestLayout()
                view?.invalidate()
            }
        }.start()
    }

    private fun startSpinning() {
        spinAnimator?.cancel()
        spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1200
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { a ->
                spinAngle = a.animatedValue as Float
                view?.spinAngle = spinAngle
                view?.invalidate()
            }
        }
        spinAnimator!!.start()
    }

    private fun stopSpinning() {
        spinAnimator?.cancel()
        spinAnimator = null
    }

    private fun scheduleDismiss(delayMs: Long) {
        cancelDismiss()
        dismissRunnable = Runnable { hide() }
        handler.postDelayed(dismissRunnable!!, delayMs)
    }

    private fun cancelDismiss() {
        dismissRunnable?.let { handler.removeCallbacks(it) }
        dismissRunnable = null
    }

    private fun handleDecline() {
        hide()
        context.sendBroadcast(
            android.content.Intent(AirDropBroadcastReceiver.ACTION_DECLINE_REQUEST)
                .setPackage(context.packageName)
        )
    }

    private fun handleAccept(v: IslandView) {
        // Collapse immediately into compact transfer pill (progress = -1 = indeterminate)
        val transferData = v.data.copy(stage = Stage.TRANSFER, expanded = false, detail = "Receiving…", progress = -1)
        v.data = transferData
        animateExpand(from = expandFraction, to = 0f)
        startSpinning()
        context.sendBroadcast(
            android.content.Intent(AirDropBroadcastReceiver.ACTION_ACCEPT_REQUEST)
                .setPackage(context.packageName)
        )
    }

    // ── dp / sp helpers ───────────────────────────────────────────────────────

    private fun dpToPx(dp: Float): Float =
        dp * context.resources.displayMetrics.density

    private fun spToPx(sp: Float): Float =
        sp * context.resources.displayMetrics.density * context.resources.configuration.fontScale

    // ── Inner View ────────────────────────────────────────────────────────────

    inner class IslandView(ctx: Context, var data: IslandData) : View(ctx) {

        var onDecline: () -> Unit = {}
        var onAccept: () -> Unit = {}
        var onToggleExpand: () -> Unit = {}

        var expandFraction: Float = if (data.stage == Stage.ASK) 1f else 0f
        var spinAngle: Float = 0f

        /** Camera centre in this view's local coordinate space (set by attachView) */
        var cameraCentreYInView: Float = dpToPx(PILL_H_DP) / 2f

        // Touch hit-areas
        private val declineRect = RectF()
        private val acceptRect  = RectF()

        // Cached pill dimensions
        private val compactH get() = dpToPx(PILL_H_DP)
        private val expandedAskH get() = dpToPx(PILL_EXPANDED_ASK_H_DP)
        private val expandedTransferH get() = dpToPx(PILL_EXPANDED_TRANSFER_H_DP)
        private val compactW get() = dpToPx(PILL_COMPACT_W_DP)
        private val expandedMaxW get() = (resources.displayMetrics.widthPixels * 0.82f)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val expH = if (data.stage == Stage.ASK) expandedAskH else expandedTransferH
            val w = lerp(compactW, expandedMaxW, expandFraction).roundToInt()
            val h = lerp(compactH, expH, expandFraction).roundToInt()
            setMeasuredDimension(w, h)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f

            // Pure OLED black pill
            bgPaint.color = colBlack
            canvas.drawRoundRect(0f, 0f, w, h, r, r, bgPaint)

            if (expandFraction < 0.1f) {
                drawCompact(canvas, w, h)
            } else if (expandFraction >= 0.9f) {
                drawExpanded(canvas, w, h)
            } else {
                // Cross-fade
                drawCompact(canvas, w, h)
                val alpha = ((expandFraction - 0.1f) / 0.8f).coerceIn(0f, 1f)
                val saved = canvas.saveLayerAlpha(0f, 0f, w, h, (alpha * 255).toInt())
                drawExpanded(canvas, w, h)
                canvas.restoreToCount(saved)
            }
        }

        // ── Compact drawing ────────────────────────────────────────────────────

        private fun drawCompact(canvas: Canvas, w: Float, h: Float) {
            val cy = h / 2f
            // Camera ring is centred on the camera punch-hole within the view
            val camCY = cameraCentreYInView.coerceIn(h * 0.1f, h * 0.9f)
            val camCX = w / 2f

            val ringR = dpToPx(RING_RADIUS_DP)

            // ── Left zone: AirDrop icon (between left pill edge and camera ring) ──
            val leftIconCX = (camCX - ringR - dpToPx(28f)).coerceAtLeast(dpToPx(28f))
            drawAirDropIcon(canvas, leftIconCX, camCY, dpToPx(10f))

            // ── Camera ring ─────────────────────────────────────────────────────
            val oval = RectF(camCX - ringR, camCY - ringR, camCX + ringR, camCY + ringR)
            // Track background
            canvas.drawArc(oval, 0f, 360f, false, ringBgPaint)

            when {
                data.stage == Stage.DONE -> {
                    // Solid green ring
                    ringFgPaint.color = colGrn
                    canvas.drawArc(oval, -90f, 360f, false, ringFgPaint)
                }
                data.progress >= 0 -> {
                    // Determinate — Apple blue → green at 100
                    val sweep = 360f * (data.progress / 100f).coerceIn(0f, 1f)
                    val ringColor = if (data.progress >= 100) colGrn else colBlu
                    ringGlowPaint.color = ringColor
                    ringFgPaint.color = ringColor
                    canvas.drawArc(oval, -90f, sweep, false, ringGlowPaint)
                    canvas.drawArc(oval, -90f, sweep, false, ringFgPaint)
                }
                else -> {
                    // Indeterminate spinning arc
                    ringGlowPaint.color = colBlu
                    ringFgPaint.color = colBlu
                    canvas.drawArc(oval, spinAngle, 270f, false, ringGlowPaint)
                    canvas.drawArc(oval, spinAngle, 270f, false, ringFgPaint)
                }
            }

            // ── Right zone: percentage or checkmark ─────────────────────────────
            val rightZoneCX = (camCX + ringR + dpToPx(28f)).coerceAtMost(w - dpToPx(16f))
            val textSize = dpToPx(13f)
            pctPaint.textSize = textSize

            when {
                data.stage == Stage.DONE -> {
                    pctPaint.color = colGrn
                    canvas.drawText("✓", rightZoneCX, camCY + textSize * 0.38f, pctPaint)
                }
                data.progress >= 0 -> {
                    pctPaint.color = colWhite
                    canvas.drawText("${data.progress}%", rightZoneCX, camCY + textSize * 0.38f, pctPaint)
                }
                else -> {
                    // Indeterminate: show •••
                    dotsPaint.textSize = textSize * 0.9f
                    canvas.drawText("•••", rightZoneCX, camCY + textSize * 0.38f, dotsPaint)
                }
            }

            // ── Expanded detail strip (TRANSFER expanded only) ──────────────────
            if (data.stage == Stage.TRANSFER && data.expanded && data.detail.isNotBlank()) {
                val detailY = h - dpToPx(8f)
                detailPaint.textSize = dpToPx(11f)
                // Build "sender · file · detail" if detail has content
                val line = buildString {
                    if (data.sender.isNotBlank()) { append(data.sender.take(16)); append(" · ") }
                    if (data.fileName.isNotBlank()) { append(data.fileName.take(18)); append(" · ") }
                    append(data.detail)
                }
                canvas.drawText(line, w / 2f, detailY, detailPaint)
            }
        }

        // ── Expanded ASK drawing ───────────────────────────────────────────────

        private fun drawExpanded(canvas: Canvas, w: Float, h: Float) {
            if (data.stage == Stage.ASK) drawExpandedAsk(canvas, w, h)
        }

        private fun drawExpandedAsk(canvas: Canvas, w: Float, h: Float) {
            val pad = dpToPx(20f)
            val iconR = dpToPx(16f)
            val iconCX = pad + iconR
            val topAreaH = h * 0.52f

            // Camera ring centred in the top half
            val camCX = w / 2f
            val camCY = topAreaH * 0.42f
            val ringR = dpToPx(RING_RADIUS_DP * 1.4f)

            // Ring background
            val oval = RectF(camCX - ringR, camCY - ringR, camCX + ringR, camCY + ringR)
            canvas.drawArc(oval, 0f, 360f, false, ringBgPaint)
            // Indeterminate arc (ask = no progress yet)
            ringFgPaint.color = colBlu
            ringGlowPaint.color = colBlu
            canvas.drawArc(oval, spinAngle, 270f, false, ringGlowPaint)
            canvas.drawArc(oval, spinAngle, 270f, false, ringFgPaint)

            // AirDrop icon to the left of the ring
            val iconY = camCY
            val lIconCX = (camCX - ringR - dpToPx(32f)).coerceAtLeast(pad + iconR)
            drawAirDropIcon(canvas, lIconCX, iconY, dpToPx(12f))

            // Sender name centred below ring
            titlePaint.textSize = dpToPx(15f)
            titlePaint.textAlign = Paint.Align.CENTER
            canvas.drawText(data.sender.take(24), camCX, camCY + ringR + dpToPx(16f), titlePaint)

            // File name centred below sender
            bodyPaint.textSize = dpToPx(12f)
            bodyPaint.textAlign = Paint.Align.CENTER
            bodyPaint.color = colGray
            canvas.drawText(data.fileName.take(32), camCX, camCY + ringR + dpToPx(32f), bodyPaint)

            // Reset aligns
            titlePaint.textAlign = Paint.Align.LEFT
            bodyPaint.textAlign = Paint.Align.LEFT

            // ── Buttons ────────────────────────────────────────────────────────
            val btnY = h * 0.78f
            val btnR = dpToPx(26f)
            val decX = w * 0.3f
            val accX = w * 0.7f

            // Decline — round red circle with ✕
            btnBgPaint.color = colRed
            btnBgPaint.alpha = 230
            canvas.drawCircle(decX, btnY, btnR, btnBgPaint)
            btnTextPaint.textSize = dpToPx(17f)
            canvas.drawText("✕", decX, btnY + dpToPx(6f), btnTextPaint)
            declineRect.set(decX - btnR, btnY - btnR, decX + btnR, btnY + btnR)

            // Accept — round green/blue circle with ✓
            btnBgPaint.color = colGrn
            btnBgPaint.alpha = 230
            canvas.drawCircle(accX, btnY, btnR, btnBgPaint)
            canvas.drawText("✓", accX, btnY + dpToPx(6f), btnTextPaint)
            acceptRect.set(accX - btnR, btnY - btnR, accX + btnR, btnY + btnR)
        }

        // ── AirDrop concentric-waves icon ──────────────────────────────────────

        private fun drawAirDropIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            // Filled centre dot
            iconPaint.style = Paint.Style.FILL
            iconPaint.alpha = 220
            iconPaint.color = colWhite
            canvas.drawCircle(cx, cy, r * 0.28f, iconPaint)

            // Two upward-facing concentric arcs (waves)
            iconPaint.style = Paint.Style.STROKE
            iconPaint.strokeCap = Paint.Cap.ROUND
            iconPaint.color = colBlu

            iconPaint.strokeWidth = r * 0.18f
            iconPaint.alpha = 200
            val oval1 = RectF(cx - r * 0.65f, cy - r * 0.65f, cx + r * 0.65f, cy + r * 0.65f)
            canvas.drawArc(oval1, 210f, 120f, false, iconPaint)

            iconPaint.strokeWidth = r * 0.14f
            iconPaint.alpha = 150
            val oval2 = RectF(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(oval2, 210f, 120f, false, iconPaint)

            // Reset
            iconPaint.style = Paint.Style.FILL
            iconPaint.strokeWidth = 0f
            iconPaint.alpha = 255
        }

        // ── Touch ──────────────────────────────────────────────────────────────

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                val x = event.x; val y = event.y
                when {
                    data.stage == Stage.ASK && expandFraction > 0.6f -> {
                        when {
                            declineRect.contains(x, y) -> { onDecline(); return true }
                            acceptRect.contains(x, y)  -> { onAccept();  return true }
                        }
                    }
                    data.stage == Stage.TRANSFER -> {
                        onToggleExpand()
                        return true
                    }
                }
            }
            return true // consume all touches
        }
    }

    // ── Constants ─────────────────────────────────────────────────────────────

    companion object {
        private const val TAG = "AirDropIsland"

        // Design values in dp (Razr 60 Ultra ~440 ppi ≈ 2.75× density)
        private const val PILL_H_DP                  = 44f   // compact height
        private const val PILL_COMPACT_W_DP          = 160f  // compact width (left icon + ring + right label)
        private const val PILL_EXPANDED_ASK_H_DP     = 220f
        private const val PILL_EXPANDED_TRANSFER_H_DP = 76f
        private const val RING_RADIUS_DP             = 14f   // ring radius around camera

        @Volatile private var sInstance: AirDropIslandOverlay? = null
        private val INSTANCE_LOCK = Any()

        fun get(context: Context): AirDropIslandOverlay =
            sInstance ?: synchronized(INSTANCE_LOCK) {
                sInstance ?: AirDropIslandOverlay(context.applicationContext).also { sInstance = it }
            }

        fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t.coerceIn(0f, 1f)
    }
}
