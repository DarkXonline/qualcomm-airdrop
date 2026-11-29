package com.th0rgal.razrairdrop

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import androidx.core.animation.addListener
import kotlin.math.min

/**
 * Apple Dynamic Island–style overlay pill for AirDrop, centered at the top of the screen
 * around the Razr 60 Ultra's front camera punch-hole.
 *
 * States:
 *  - ASK     : expanded pill — sender name, filename, Decline/Accept buttons
 *  - TRANSFER: compact pill — AirDrop icon + indeterminate/progress ring, expandable status line
 *  - DONE    : compact pill — green checkmark, auto-dismisses after 2.5 s
 *  - HIDDEN  : overlay removed from WindowManager
 *
 * All drawing is Canvas-based to avoid an additional Compose dependency inside a system
 * overlay window (which would require its own lifecycle). Animations use ValueAnimator.
 */
class AirDropIslandOverlay(private val context: Context) {

    // ── State machine ─────────────────────────────────────────────────────────

    enum class Stage { HIDDEN, ASK, TRANSFER, DONE }

    data class IslandData(
        val sender: String = "",
        val fileName: String = "",
        val stage: Stage = Stage.HIDDEN,
        val statusLine: String = "",   // e.g. "Sending to MacBook Air…"
        val progress: Float = -1f,     // 0..1  or -1 for indeterminate
        var expanded: Boolean = false, // compact/expanded toggle for TRANSFER
    )

    // ── Colours ───────────────────────────────────────────────────────────────

    private val obsidian   = Color.parseColor("#0B0B0F")
    private val borderClr  = Color.parseColor("#2A2A32")
    private val appleBlu   = Color.parseColor("#0A84FF")
    private val appleGrn   = Color.parseColor("#30D158")
    private val appleRed   = Color.parseColor("#FF453A")
    private val textWhite  = Color.parseColor("#F5F5F7")
    private val textGray   = Color.parseColor("#8E8E93")

    // ── Paints ────────────────────────────────────────────────────────────────

    private val bgPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = obsidian }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = borderClr; style = Paint.Style.STROKE; strokeWidth = 1.5f
    }
    private val titlePaint  = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textWhite; textSize = 44f; isFakeBoldText = true
    }
    private val bodyPaint   = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textGray; textSize = 36f
    }
    private val ringBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3A3A3C"); style = Paint.Style.STROKE; strokeWidth = 8f
    }
    private val ringFgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = appleBlu; style = Paint.Style.STROKE; strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val checkPaint  = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = appleGrn; style = Paint.Style.STROKE; strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val iconPaint   = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = appleBlu }
    private val declinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = appleRed }
    private val acceptPaint  = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = appleGrn }
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textWhite; textSize = 44f; isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }

    // ── WindowManager ─────────────────────────────────────────────────────────

    private val wm by lazy { context.getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private val handler = Handler(Looper.getMainLooper())
    private var view: IslandView? = null

    // ── Animation ─────────────────────────────────────────────────────────────

    /** 0f = compact  1f = fully expanded */
    private var expandFraction = 0f
    private var ringAngle = 0f   // indeterminate sweep start angle (degrees)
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
                Stage.TRANSFER -> startSpinning()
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

    fun hasOverlayPermission(): Boolean =
        Settings.canDrawOverlays(context)

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun attachView(data: IslandData) {
        val v = IslandView(context, data)
        v.onDecline = { handleDecline() }
        v.onAccept  = { handleAccept(v) }
        v.onToggleExpand = { v.data = v.data.copy(expanded = !v.data.expanded); v.invalidate() }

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
            y = STATUS_BAR_OFFSET_PX
        }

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
            interpolator = OvershootInterpolator(1.6f)
            addUpdateListener { a ->
                expandFraction = a.animatedValue as Float
                view?.expandFraction = expandFraction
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
                ringAngle = a.animatedValue as Float
                view?.ringAngle = ringAngle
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
        // Immediately collapse to compact transfer pill
        val transferData = v.data.copy(stage = Stage.TRANSFER, expanded = false, statusLine = "Receiving…")
        v.data = transferData
        animateExpand(from = expandFraction, to = 0f)
        startSpinning()

        context.sendBroadcast(
            android.content.Intent(AirDropBroadcastReceiver.ACTION_ACCEPT_REQUEST)
                .setPackage(context.packageName)
        )
    }

    // ── Inner View ────────────────────────────────────────────────────────────

    inner class IslandView(ctx: Context, var data: IslandData) : View(ctx) {

        var onDecline: () -> Unit = {}
        var onAccept: () -> Unit = {}
        var onToggleExpand: () -> Unit = {}

        var expandFraction: Float = if (data.stage == Stage.ASK) 1f else 0f
        var ringAngle: Float = 0f

        // Touch areas in view coordinates
        private val declineRect = RectF()
        private val acceptRect  = RectF()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val screenW = resources.displayMetrics.widthPixels
            val compactW = PILL_COMPACT_W
            val expandedW = (screenW * 0.78f).toInt().coerceAtMost(PILL_EXPANDED_MAX_W)
            val w = lerp(compactW.toFloat(), expandedW.toFloat(), expandFraction).toInt()

            val compactH = PILL_H
            val expandedH = if (data.stage == Stage.ASK) PILL_EXPANDED_ASK_H
                            else PILL_EXPANDED_TRANSFER_H
            val h = lerp(compactH.toFloat(), expandedH.toFloat(), expandFraction).toInt()

            setMeasuredDimension(w, h)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f

            // Pill background
            canvas.drawRoundRect(0f, 0f, w, h, r, r, bgPaint)
            canvas.drawRoundRect(0.75f, 0.75f, w - 0.75f, h - 0.75f, r - 0.75f, r - 0.75f, borderPaint)

            if (expandFraction < 0.1f) {
                drawCompact(canvas, w, h)
            } else {
                val alpha = ((expandFraction - 0.1f) / 0.9f).coerceIn(0f, 1f)
                drawCompact(canvas, w, h)
                val saved = canvas.saveLayerAlpha(0f, 0f, w, h, (alpha * 255).toInt())
                drawExpanded(canvas, w, h)
                canvas.restoreToCount(saved)
            }
        }

        private fun drawCompact(canvas: Canvas, w: Float, h: Float) {
            val cx = w / 2f
            val cy = h / 2f
            val iconR = h * 0.28f

            when (data.stage) {
                Stage.DONE -> {
                    // Green checkmark ring
                    val ringR = h * 0.3f
                    val oval = RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
                    ringFgPaint.color = appleGrn
                    canvas.drawArc(oval, -90f, 360f, false, ringFgPaint)
                    // Draw ✓ glyph
                    checkPaint.color = appleGrn
                    val s = ringR * 0.5f
                    canvas.drawLine(cx - s, cy, cx - s * 0.2f, cy + s * 0.7f, checkPaint)
                    canvas.drawLine(cx - s * 0.2f, cy + s * 0.7f, cx + s * 0.9f, cy - s * 0.6f, checkPaint)
                }
                Stage.TRANSFER, Stage.ASK -> {
                    // AirDrop icon (simple radiating arc icon)
                    drawAirDropIcon(canvas, cx - iconR * 2.2f, cy, iconR)

                    // Progress ring on the right of the pill
                    val ringCx = cx + iconR * 2.2f
                    val ringR2 = h * 0.28f
                    val oval = RectF(ringCx - ringR2, cy - ringR2, ringCx + ringR2, cy + ringR2)
                    canvas.drawArc(oval, 0f, 360f, false, ringBgPaint)
                    if (data.progress >= 0f) {
                        ringFgPaint.color = appleBlu
                        canvas.drawArc(oval, -90f, 360f * data.progress, false, ringFgPaint)
                    } else {
                        // indeterminate spin
                        ringFgPaint.color = appleBlu
                        canvas.drawArc(oval, ringAngle, 270f, false, ringFgPaint)
                    }
                }
                else -> {}
            }

            // Expanded status line below (TRANSFER expanded)
            if (data.stage == Stage.TRANSFER && data.expanded && data.statusLine.isNotBlank()) {
                bodyPaint.textAlign = Paint.Align.CENTER
                canvas.drawText(data.statusLine, w / 2f, h - 20f, bodyPaint)
                bodyPaint.textAlign = Paint.Align.LEFT
            }
        }

        private fun drawExpanded(canvas: Canvas, w: Float, h: Float) {
            if (data.stage == Stage.ASK) drawExpandedAsk(canvas, w, h)
        }

        private fun drawExpandedAsk(canvas: Canvas, w: Float, h: Float) {
            val pad = 56f
            val iconR = 42f
            val cx = pad + iconR

            // AirDrop icon (larger)
            drawAirDropIcon(canvas, cx, h * 0.38f, iconR)

            // Sender name
            titlePaint.textSize = 44f
            canvas.drawText(data.sender.take(22), cx + iconR + 28f, h * 0.33f, titlePaint)

            // File name
            bodyPaint.textSize = 36f
            bodyPaint.textAlign = Paint.Align.LEFT
            val fileText = data.fileName.take(28)
            canvas.drawText(fileText, cx + iconR + 28f, h * 0.33f + 54f, bodyPaint)

            // Decline button (red circle, left)
            val btnY = h * 0.72f
            val btnR = 72f
            val decX = w * 0.3f
            val accX = w * 0.7f

            declinePaint.alpha = 220
            canvas.drawCircle(decX, btnY, btnR, declinePaint)
            btnTextPaint.textSize = 44f
            canvas.drawText("✕", decX, btnY + 16f, btnTextPaint)
            declineRect.set(decX - btnR, btnY - btnR, decX + btnR, btnY + btnR)

            acceptPaint.alpha = 220
            canvas.drawCircle(accX, btnY, btnR, acceptPaint)
            canvas.drawText("✓", accX, btnY + 16f, btnTextPaint)
            acceptRect.set(accX - btnR, btnY - btnR, accX + btnR, btnY + btnR)
        }

        private fun drawAirDropIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            // Simplified AirDrop: filled center circle + 2 radiating arcs
            iconPaint.alpha = 220
            canvas.drawCircle(cx, cy, r * 0.38f, iconPaint)
            val stroke = r * 0.22f
            iconPaint.style = Paint.Style.STROKE
            iconPaint.strokeWidth = stroke
            iconPaint.strokeCap = Paint.Cap.ROUND
            val oval1 = RectF(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
            canvas.drawArc(oval1, 210f, 120f, false, iconPaint)
            val oval2 = RectF(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(oval2, 210f, 120f, false, iconPaint)
            iconPaint.style = Paint.Style.FILL
            iconPaint.strokeWidth = 0f
        }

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
                        requestLayout()
                        return true
                    }
                }
            }
            return true // consume all touches so they don't fall through
        }
    }

    // ── Constants ─────────────────────────────────────────────────────────────

    companion object {
        private const val TAG = "AirDropIsland"

        /** Y offset below the status bar to sit around the punch-hole */
        private const val STATUS_BAR_OFFSET_PX = 20

        // dp values expressed in px at 480 dpi (Razr 60 Ultra ~440 ppi)
        private const val PILL_H              = 148   // px compact height
        private const val PILL_COMPACT_W      = 420   // px compact width
        private const val PILL_EXPANDED_MAX_W = 1200
        private const val PILL_EXPANDED_ASK_H      = 580
        private const val PILL_EXPANDED_TRANSFER_H = 220

        private val INSTANCE_LOCK = Any()

        @Volatile private var sInstance: AirDropIslandOverlay? = null

        fun get(context: Context): AirDropIslandOverlay {
            return sInstance ?: synchronized(INSTANCE_LOCK) {
                sInstance ?: AirDropIslandOverlay(context.applicationContext).also { sInstance = it }
            }
        }

        fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t.coerceIn(0f, 1f)
    }
}
