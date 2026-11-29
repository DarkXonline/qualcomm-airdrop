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
 * "Camera Ring + Split Pill" Dynamic Island for AirDrop on the Razr 60 Ultra.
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
 *
 * Fix #1: Pixel-perfect camera ring alignment using FLAG_LAYOUT_IN_SCREEN,
 *         FLAG_LAYOUT_NO_LIMITS, LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, params.y = 0,
 *         and reading windowManager.currentWindowMetrics.windowInsets.displayCutout
 *         .boundingRectTop for the exact physical cutoutRect.centerY() / height().
 * Fix #2: Authentic Apple AirDrop icon — 3 concentric open-bottom arcs (270° sweep,
 *         135° start, Paint.Cap.ROUND) + solid centre dot, in #0A84FF.
 * Fix #3: Sleek Ask card — OLED black, 28 dp radius, hairline border, 38 dp badge,
 *         ellipsized text, Canvas-drawn ✕/✓ buttons (no misaligned Unicode).
 * Fix #4: Progress display — show "${progress}%" when 0..100, else compact MB from
 *         detail (e.g. "4.2M"), only "•••" when both are absent.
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

    private val colBlack    = Color.parseColor("#000000")  // pure OLED
    private val colBlu      = Color.parseColor("#0A84FF")  // Apple blue
    private val colGrn      = Color.parseColor("#30D158")  // Apple green
    private val colRedBg    = Color.parseColor("#FF3B30")  // Decline bg (20% alpha applied below)
    private val colRedIcon  = Color.parseColor("#FF453A")  // Decline icon stroke
    private val colWhite    = Color.parseColor("#F5F5F7")
    private val colMuted    = Color.parseColor("#9A9AA3")
    private val colGray     = Color.parseColor("#8E8E93")
    private val colRingBg   = Color.parseColor("#2C2C2E")
    private val colBorder   = Color.parseColor("#26262C")
    private val colBadgeBg  = Color.parseColor("#0F2744")  // dark blue tint for badge

    // ── Paints ────────────────────────────────────────────────────────────────

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colBlack }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colBorder; style = Paint.Style.STROKE; strokeWidth = dpToPx(1f)
    }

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

    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)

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
        color = colMuted; textAlign = Paint.Align.LEFT
    }
    private val btnBgPaint  = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dpToPx(2f); strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    // ── WindowManager ─────────────────────────────────────────────────────────

    private val wm by lazy { context.getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private val handler = Handler(Looper.getMainLooper())
    private var view: IslandView? = null

    // ── Camera punch-hole position ────────────────────────────────────────────

    /**
     * Exact physical Y-centre and diameter of the camera punch-hole in screen pixels,
     * read once from DisplayCutout.boundingRectTop via currentWindowMetrics.
     * Falls back to sensible defaults for the Razr 60 Ultra if unavailable.
     */
    private var cutoutCenterY: Float = -1f
    private var cutoutDiameter: Float = -1f

    private fun queryCutout() {
        if (cutoutCenterY >= 0f) return
        val insets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.windowInsets
        } else null
        val rect = insets?.displayCutout?.boundingRectTop
        if (rect != null && !rect.isEmpty) {
            // boundingRectTop spans from y=0 to the bottom of the cutout; use rect.width()
            // clamped to a tight physical lens size (~20 dp) and anchor to rect.bottom.
            val lensDiam = rect.width().toFloat().coerceIn(dpToPx(14f), dpToPx(20f))
            cutoutDiameter = lensDiam
            cutoutCenterY  = (rect.bottom.toFloat() - lensDiam / 2f).coerceAtLeast(dpToPx(18f))
            Log.d(TAG, "Cutout: centerY=$cutoutCenterY diameter=$cutoutDiameter (rect=$rect)")
        } else {
            // Razr 60 Ultra typical: ~44 px camera diameter, centre ~40 px from top
            cutoutCenterY  = dpToPx(20f)
            cutoutDiameter = dpToPx(16f)
            Log.d(TAG, "DisplayCutout unavailable; fallback centerY=$cutoutCenterY")
        }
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
        queryCutout()

        val v = IslandView(context, data)
        v.onDecline      = { handleDecline() }
        v.onAccept       = { handleAccept(v) }
        v.onToggleExpand = { v.data = v.data.copy(expanded = !v.data.expanded); v.requestLayout(); v.invalidate() }

        // Fix #1: anchor at y=0 with FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS so the
        // overlay window starts at the very top of the physical screen (behind the status bar).
        // The view draws at the cutout's physical pixel position — no guessing needed.
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 0  // anchor at top of physical screen
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }

        // The view draws ring centred at (width/2, cutoutCenterY) in screen coords
        v.cutoutCenterYPx  = cutoutCenterY
        v.cutoutDiameterPx = cutoutDiameter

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

        /** Physical camera punch-hole centre Y and diameter in screen pixels */
        var cutoutCenterYPx: Float  = dpToPx(20f)
        var cutoutDiameterPx: Float = dpToPx(16f)

        // Touch hit-areas
        private val declineRect = RectF()
        private val acceptRect  = RectF()

        // Cached pill dimensions
        private val compactH   get() = (cutoutCenterYPx * 2f).coerceAtLeast(dpToPx(PILL_H_DP))
        private val compactW   get() = dpToPx(PILL_COMPACT_W_DP)
        private val expandedAskH    get() = dpToPx(PILL_EXPANDED_ASK_H_DP)
        private val expandedTransferH get() = dpToPx(PILL_EXPANDED_TRANSFER_H_DP)
        private val expandedMaxW get() = (resources.displayMetrics.widthPixels * 0.90f)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val expH = if (data.stage == Stage.ASK) expandedAskH else expandedTransferH
            val w = if (expandFraction > 0.1f)
                lerp(compactW, expandedMaxW, expandFraction).roundToInt()
            else
                resources.displayMetrics.widthPixels  // compact: full width so cutout coords work
            val h = lerp(compactH, expH, expandFraction).roundToInt()
            setMeasuredDimension(w, h)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()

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
            // The camera ring sits at the exact physical cutout centre
            val camCY = cutoutCenterYPx.coerceIn(dpToPx(10f), h - dpToPx(10f))
            val camCX = w / 2f

            // Fix #1: ring radius hugs the actual camera lens:
            // radius = (cutoutDiameter / 2) + 4 dp
            val ringR = (cutoutDiameterPx / 2f) + dpToPx(4f)

            // ── Black pill background around the ring strip ──────────────────
            val pillTop    = camCY - ringR - dpToPx(4f)
            val pillBottom = camCY + ringR + dpToPx(4f)
            val pillLeft   = (camCX - ringR - dpToPx(60f)).coerceAtLeast(0f)
            val pillRight  = (camCX + ringR + dpToPx(60f)).coerceAtMost(w)
            val pillRad    = (pillBottom - pillTop) / 2f
            bgPaint.color = colBlack
            canvas.drawRoundRect(pillLeft, pillTop, pillRight, pillBottom, pillRad, pillRad, bgPaint)

            // ── Left zone: AirDrop icon ──────────────────────────────────────
            val leftIconCX = (camCX - ringR - dpToPx(28f)).coerceAtLeast(pillLeft + dpToPx(16f))
            drawAirDropIcon(canvas, leftIconCX, camCY, dpToPx(10f))

            // ── Camera ring ─────────────────────────────────────────────────
            val oval = RectF(camCX - ringR, camCY - ringR, camCX + ringR, camCY + ringR)
            canvas.drawArc(oval, 0f, 360f, false, ringBgPaint)

            when {
                data.stage == Stage.DONE -> {
                    ringFgPaint.color = colGrn
                    canvas.drawArc(oval, -90f, 360f, false, ringFgPaint)
                }
                data.progress in 0..100 -> {
                    val sweep = 360f * (data.progress / 100f).coerceIn(0f, 1f)
                    val ringColor = if (data.progress >= 100) colGrn else colBlu
                    ringGlowPaint.color = ringColor
                    ringFgPaint.color   = ringColor
                    canvas.drawArc(oval, -90f, sweep, false, ringGlowPaint)
                    canvas.drawArc(oval, -90f, sweep, false, ringFgPaint)
                }
                else -> {
                    // Indeterminate spinning arc
                    ringGlowPaint.color = colBlu
                    ringFgPaint.color   = colBlu
                    canvas.drawArc(oval, spinAngle, 270f, false, ringGlowPaint)
                    canvas.drawArc(oval, spinAngle, 270f, false, ringFgPaint)
                }
            }

            // ── Right zone: Fix #4 — percentage, compact MB, or ••• ─────────
            val rightZoneCX = (camCX + ringR + dpToPx(28f)).coerceAtMost(pillRight - dpToPx(8f))
            val textSize = dpToPx(13f)
            pctPaint.textSize = textSize

            when {
                data.stage == Stage.DONE -> {
                    pctPaint.color = colGrn
                    canvas.drawText("✓", rightZoneCX, camCY + textSize * 0.38f, pctPaint)
                }
                data.progress in 0..100 -> {
                    pctPaint.color = colWhite
                    canvas.drawText("${data.progress}%", rightZoneCX, camCY + textSize * 0.38f, pctPaint)
                }
                data.detail.isNotBlank() -> {
                    // Compact MB string: take everything before "/" or " " to get e.g. "4.2M"
                    val compactMb = data.detail
                        .substringBefore("/").trim()
                        .replace(Regex("\\s?MB$"), "M")
                        .replace(Regex("\\s?MiB$"), "M")
                        .take(6)
                    dotsPaint.textSize = textSize * 0.9f
                    dotsPaint.color = colGray
                    canvas.drawText(compactMb, rightZoneCX, camCY + textSize * 0.38f, dotsPaint)
                }
                else -> {
                    // Truly indeterminate — no progress, no detail
                    dotsPaint.textSize = textSize * 0.9f
                    dotsPaint.color = colGray
                    canvas.drawText("•••", rightZoneCX, camCY + textSize * 0.38f, dotsPaint)
                }
            }

            // ── Expanded detail strip (TRANSFER expanded only) ──────────────
            if (data.stage == Stage.TRANSFER && data.expanded && data.detail.isNotBlank()) {
                val detailY = camCY + ringR + dpToPx(14f)
                detailPaint.textSize = dpToPx(11f)
                val line = buildString {
                    if (data.sender.isNotBlank()) { append(data.sender.take(16)); append(" · ") }
                    if (data.fileName.isNotBlank()) { append(data.fileName.take(18)); append(" · ") }
                    append(data.detail)
                }
                canvas.drawText(line, w / 2f, detailY, detailPaint)
            }
        }

        // ── Expanded ASK drawing (Fix #3) ─────────────────────────────────────

        private fun drawExpanded(canvas: Canvas, w: Float, h: Float) {
            if (data.stage == Stage.ASK) drawExpandedAsk(canvas, w, h)
        }

        private fun drawExpandedAsk(canvas: Canvas, w: Float, h: Float) {
            val radius = dpToPx(28f)

            // Fix #3: OLED black rounded card
            bgPaint.color = colBlack
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, bgPaint)

            // 1 dp hairline border #26262C
            canvas.drawRoundRect(
                dpToPx(0.5f), dpToPx(0.5f),
                w - dpToPx(0.5f), h - dpToPx(0.5f),
                radius, radius, borderPaint
            )

            val pad = dpToPx(16f)
            val badgeR = dpToPx(19f)   // 38 dp diameter circle

            // Camera cutout area: generous top padding so card content starts below the lens
            val contentTop = cutoutCenterYPx + (cutoutDiameterPx / 2f) + dpToPx(14f)

            // ── Left: 38 dp blue-tinted badge with AirDrop icon ────────────
            val badgeCX = pad + badgeR
            val badgeCY = contentTop + badgeR
            btnBgPaint.color = colBadgeBg
            btnBgPaint.alpha = 255
            canvas.drawCircle(badgeCX, badgeCY, badgeR, btnBgPaint)
            drawAirDropIcon(canvas, badgeCX, badgeCY, dpToPx(11f))

            // ── Centre: sender name + filename ──────────────────────────────
            val textLeft  = badgeCX + badgeR + dpToPx(12f)
            val btnW      = dpToPx(38f)
            val btnSpacing = dpToPx(10f)
            val textRight = w - pad - btnW * 2 - btnSpacing - dpToPx(4f)

            titlePaint.textSize  = spToPx(14f)
            titlePaint.textAlign = Paint.Align.LEFT
            // Ellipsize sender name to fit
            val senderDisplay = ellipsize(data.sender, titlePaint, textRight - textLeft)
            canvas.drawText(senderDisplay, textLeft, badgeCY - dpToPx(4f), titlePaint)

            bodyPaint.textSize  = spToPx(12f)
            bodyPaint.textAlign = Paint.Align.LEFT
            bodyPaint.color     = colMuted
            val fileDisplay = ellipsize(data.fileName, bodyPaint, textRight - textLeft)
            canvas.drawText(fileDisplay, textLeft, badgeCY + dpToPx(14f), bodyPaint)

            // ── Right: Decline (✕) + Accept (✓) buttons ───────────────────
            val accX  = w - pad - btnW / 2f
            val decX  = accX - btnSpacing - btnW
            val btnCY = badgeCY

            // Decline: dark-red bg (20% opacity = 0x33), #FF453A icon stroke
            btnBgPaint.color = colRedBg
            btnBgPaint.alpha = 51   // 20%
            canvas.drawCircle(decX, btnCY, btnW / 2f, btnBgPaint)
            // Draw ✕ with two crossed lines
            val xSize = dpToPx(7f)
            btnIconPaint.color = colRedIcon
            canvas.drawLine(decX - xSize, btnCY - xSize, decX + xSize, btnCY + xSize, btnIconPaint)
            canvas.drawLine(decX + xSize, btnCY - xSize, decX - xSize, btnCY + xSize, btnIconPaint)
            declineRect.set(decX - btnW / 2f, btnCY - btnW / 2f, decX + btnW / 2f, btnCY + btnW / 2f)

            // Accept: solid green, white ✓ stroke
            btnBgPaint.color = colGrn
            btnBgPaint.alpha = 255
            canvas.drawCircle(accX, btnCY, btnW / 2f, btnBgPaint)
            // Draw ✓ with two line segments
            val ckW = dpToPx(7f)
            val ckH = dpToPx(5f)
            btnIconPaint.color = colWhite
            // Left leg of checkmark
            canvas.drawLine(accX - ckW, btnCY, accX - ckW * 0.2f, btnCY + ckH, btnIconPaint)
            // Right leg of checkmark
            canvas.drawLine(accX - ckW * 0.2f, btnCY + ckH, accX + ckW, btnCY - ckH, btnIconPaint)
            acceptRect.set(accX - btnW / 2f, btnCY - btnW / 2f, accX + btnW / 2f, btnCY + btnW / 2f)
        }

        /** Simple paint-based text ellipsizer */
        private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
            if (maxWidth <= 0f || paint.measureText(text) <= maxWidth) return text
            val ellipsis = "…"
            val ellW = paint.measureText(ellipsis)
            var end = text.length
            while (end > 0 && paint.measureText(text.substring(0, end)) + ellW > maxWidth) end--
            return text.substring(0, end.coerceAtLeast(0)) + ellipsis
        }

        // ── Fix #2: Authentic Apple AirDrop icon ──────────────────────────────
        // 3 concentric open-bottom arcs: 270° sweep starting at 135°
        // (leaves a clean 90° V-gap at the bottom centred at 90°/270°)
        // + solid centre dot, all in #0A84FF, Paint.Cap.ROUND

        private fun drawAirDropIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            iconPaint.color  = colBlu
            iconPaint.alpha  = 255

            // ── 3 concentric arcs, open-bottom ──────────────────────────────
            iconPaint.style     = Paint.Style.STROKE
            iconPaint.strokeCap = Paint.Cap.ROUND

            // Arc 1 — innermost
            iconPaint.strokeWidth = r * 0.20f
            val r1 = r * 0.38f
            val ov1 = RectF(cx - r1, cy - r1, cx + r1, cy + r1)
            canvas.drawArc(ov1, 135f, 270f, false, iconPaint)

            // Arc 2 — middle
            iconPaint.strokeWidth = r * 0.17f
            val r2 = r * 0.68f
            val ov2 = RectF(cx - r2, cy - r2, cx + r2, cy + r2)
            canvas.drawArc(ov2, 135f, 270f, false, iconPaint)

            // Arc 3 — outermost
            iconPaint.strokeWidth = r * 0.14f
            val r3 = r * 0.98f
            val ov3 = RectF(cx - r3, cy - r3, cx + r3, cy + r3)
            canvas.drawArc(ov3, 135f, 270f, false, iconPaint)

            // ── Solid centre dot ─────────────────────────────────────────────
            iconPaint.style       = Paint.Style.FILL
            iconPaint.strokeWidth = 0f
            canvas.drawCircle(cx, cy, r * 0.18f, iconPaint)

            // Reset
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

        private const val PILL_H_DP                   = 44f
        private const val PILL_COMPACT_W_DP           = 160f
        private const val PILL_EXPANDED_ASK_H_DP      = 160f
        private const val PILL_EXPANDED_TRANSFER_H_DP = 76f

        @Volatile private var sInstance: AirDropIslandOverlay? = null
        private val INSTANCE_LOCK = Any()

        fun get(context: Context): AirDropIslandOverlay =
            sInstance ?: synchronized(INSTANCE_LOCK) {
                sInstance ?: AirDropIslandOverlay(context.applicationContext).also { sInstance = it }
            }

        fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t.coerceIn(0f, 1f)
    }
}
