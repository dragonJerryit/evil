package com.yolotouchhelp.aimbot.view

import android.content.Context
import android.graphics.*
import android.view.View
import com.yolotouchhelp.aimbot.model.DetectionInfo

/**
 * Full-screen transparent overlay
 * 1. Capture range corners
 * 2. Detection boxes with class labels
 */
class OverlayCanvasView(context: Context) : View(context) {

    var rangeRadius: Int = 300
    var detections: List<DetectionInfo> = emptyList()
    var aimbotEnabled: Boolean = false
    var showCaptureRange: Boolean = false
    var showDetectionBox: Boolean = false
    var showCenterDot: Boolean = false
    var showLockRay: Boolean = false
    private var lockRayX = Float.NaN
    private var lockRayY = Float.NaN

    // Use the same soft blue-violet palette as the HTML UI.
    private val classColors = intArrayOf(
        Color.parseColor("#6366F1"),
        Color.parseColor("#5B67F0"),
        Color.parseColor("#818CF8"),
        Color.parseColor("#38BDF8"),
        Color.parseColor("#A78BFA"),
        Color.parseColor("#2DD4BF"),
        Color.parseColor("#F472B6"),
        Color.parseColor("#60A5FA"),
    )

    private fun colorForClass(classId: Int): Int =
        classColors[classId % classColors.size]

    private val paintCorner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AAB7C6FF")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }

    private val paintBox = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeJoin = Paint.Join.ROUND
    }

    private val paintBoxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val paintBoxDim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeJoin = Paint.Join.ROUND
    }

    private val paintCenter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C46366F1")
        style = Paint.Style.FILL
    }

    private val paintLockRay = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD54F")
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
    }

    private val paintLockRayOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66000000")
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
    }

    private val paintLabelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val paintLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
    }

    override fun onDraw(canvas: Canvas) {
        val __t0 = android.os.SystemClock.uptimeMillis()
        val dets = detections

        if (showCaptureRange) {
            val cx = width / 2f
            val cy = height / 2f
            val half = rangeRadius.toFloat()
            drawCornerBox(canvas, cx - half, cy - half, cx + half, cy + half)
            if (showCenterDot) canvas.drawCircle(cx, cy, 4f, paintCenter)
        }

        if (showDetectionBox && dets.isNotEmpty()) {
            val cx = width / 2f
            val cy = height / 2f
            val rangeSq = (rangeRadius * rangeRadius).toFloat()

            for (det in dets) {
                val rect = det.rect
                val boxCx = (rect.left + rect.right) * 0.5f
                val boxCy = (rect.top + rect.bottom) * 0.5f
                val dx = boxCx - cx
                val dy = boxCy - cy
                val inRange = dx * dx + dy * dy <= rangeSq
                val color = colorForClass(det.classId)
                val round = 14f

                // Draw a subtle fill plus a rounded outline so the overlay matches the new HTML cards.
                val p = if (inRange) paintBox else paintBoxDim
                p.color = if (inRange) color else Color.argb(120, Color.red(color), Color.green(color), Color.blue(color))
                paintBoxFill.color = if (inRange) {
                    Color.argb(28, Color.red(color), Color.green(color), Color.blue(color))
                } else {
                    Color.argb(14, Color.red(color), Color.green(color), Color.blue(color))
                }
                canvas.drawRoundRect(rect, round, round, paintBoxFill)
                canvas.drawRoundRect(rect, round, round, p)

                // Use a compact pill label to reduce clutter.
                val label = det.className
                val textW = paintLabel.measureText(label)
                val fm = paintLabel.fontMetrics
                val textH = fm.descent - fm.ascent
                val padX = 10f
                val padY = 6f
                val bgLeft = rect.left
                val desiredTop = rect.top - textH - padY * 2 - 8f
                val bgTop = desiredTop.coerceAtLeast(8f)
                val bgRight = bgLeft + textW + padX * 2
                val bgBottom = bgTop + textH + padY * 2
                paintLabelBg.color = Color.argb(220, Color.red(color), Color.green(color), Color.blue(color))
                canvas.drawRoundRect(bgLeft, bgTop, bgRight, bgBottom, 12f, 12f, paintLabelBg)
                val textBaseY = bgTop + padY - fm.ascent
                canvas.drawText(label, bgLeft + padX, textBaseY, paintLabel)
            }
        }

        if (showLockRay && !lockRayX.isNaN() && !lockRayY.isNaN()) {
            val cx = width / 2f
            val cy = height / 2f
            canvas.drawLine(cx, cy, lockRayX, lockRayY, paintLockRayOutline)
            canvas.drawLine(cx, cy, lockRayX, lockRayY, paintLockRay)
        }
    }

    private fun drawCornerBox(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val cornerLen = 36f
        val cr = 10f
        val p = paintCorner

        val boxW = r - l
        val boxH = b - t
        if (boxW < cornerLen * 2 + cr * 2 || boxH < cornerLen * 2 + cr * 2) return

        canvas.drawLine(l, t + cr, l, t + cornerLen, p)
        canvas.drawLine(l + cr, t, l + cornerLen, t, p)
        canvas.drawLine(r - cr, t, r - cornerLen, t, p)
        canvas.drawLine(r, t + cr, r, t + cornerLen, p)
        canvas.drawLine(l, b - cr, l, b - cornerLen, p)
        canvas.drawLine(l + cr, b, l + cornerLen, b, p)
        canvas.drawLine(r - cr, b, r - cornerLen, b, p)
        canvas.drawLine(r, b - cr, r, b - cornerLen, p)
    }

    private var perfCalls = 0
    private var perfDrawMs = 0L
    private var perfWindowStart = 0L

    /**
     * 每帧都重绘。
     *
     * 这里曾经有一层节流（minIntervalMs = 40，即最高 25 FPS），
     * 推理跑到 60fps 时框只更新 25 次/秒，表现为明显的拖影和滞后。
     * 绘制开销本身由 postInvalidateOnAnimation 按 VSYNC 合并，不需要再限流。
     */
    fun updateDetections(dets: List<DetectionInfo>) {
        detections = dets
        perfCalls++
        if (perfWindowStart == 0L) perfWindowStart = android.os.SystemClock.uptimeMillis()
        val elapsed = android.os.SystemClock.uptimeMillis() - perfWindowStart
        if (elapsed >= 5000) {
            val fps = perfCalls * 1000f / elapsed
            val line = "updateFps=${"%.1f".format(fps)} dets=${dets.size} drawMsAvg=${if (perfCalls > 0) perfDrawMs / perfCalls else 0}"
            android.util.Log.i("OverlayPerf", line)
            try {
                val pf = java.io.File(context.filesDir, "perf.log")
                if (pf.length() < 300_000) {
                    val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
                    pf.appendText("$ts OVERLAY $line\n")
                }
            } catch (_: Exception) {}
            perfCalls = 0; perfDrawMs = 0; perfWindowStart = 0L
        }
        postInvalidateOnAnimation()
    }

    fun updateLockRay(targetX: Float?, targetY: Float?) {
        lockRayX = targetX ?: Float.NaN
        lockRayY = targetY ?: Float.NaN
        postInvalidateOnAnimation()
    }
}

