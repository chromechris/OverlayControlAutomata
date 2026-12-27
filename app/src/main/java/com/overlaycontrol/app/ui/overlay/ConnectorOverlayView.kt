package com.overlaycontrol.app.ui.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.overlaycontrol.app.model.AppProfile
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Full-screen non-touchable layer drawing directional dashed arrows for ALL control links:
 *   - Watcher ──▶ Clicker (or Watcher ──▶ Watcher)
 *   - Clicker ──▶ Clicker (or Clicker ──▶ Watcher)
 *
 * Highlights the selected node's incoming and outgoing connections loudly in sky blue.
 */
class ConnectorOverlayView(context: Context) : View(context) {

    private var profile: AppProfile? = null
    private var selectedNodeId: String? = null
    private var showConnectors = true
    private var originX = 0
    private var originY = 0

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
    }

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val stepPillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(235, 13, 17, 23)
    }

    private val stepPillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    fun updateData(profile: AppProfile, selectedNodeId: String?, showConnectors: Boolean, opacity: Float) {
        this.profile = profile
        this.selectedNodeId = selectedNodeId
        this.showConnectors = showConnectors
        alpha = opacity
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        originX = loc[0]
        originY = loc[1]
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = profile ?: return
        if (!showConnectors) return

        val loc = IntArray(2)
        getLocationOnScreen(loc)
        originX = loc[0]
        originY = loc[1]

        val hasSelection = selectedNodeId != null
        for (source in p.nodes) {
            val linked = p.linkedTargetsFor(source)
            if (linked.isEmpty()) continue

            val sx = (source.x - originX).toFloat()
            val sy = (source.y - originY).toFloat()
            val startOffset = if (source.isWatchZone) (source.radiusPx + 12f) else 38f

            for ((idx, pair) in linked.withIndex()) {
                val (link, target) = pair
                val isFocused = !hasSelection ||
                    source.id == selectedNodeId ||
                    target.id == selectedNodeId

                val base = if (isFocused && hasSelection) {
                    Color.parseColor("#38BDF8")
                } else if (source.isClicker) {
                    Color.parseColor("#A78BFA") // soft violet distinguishes Clicker -> Clicker links
                } else {
                    Color.parseColor("#94A3B8") // calm slate for Watcher -> target links while paused
                }

                val alphaVal = when {
                    !source.enabled || !target.enabled -> 65
                    isFocused -> 230
                    else -> 55
                }
                val color = Color.argb(alphaVal, Color.red(base), Color.green(base), Color.blue(base))
                linePaint.color = color
                linePaint.strokeWidth = if (isFocused && hasSelection) 6.5f else 4.5f
                arrowPaint.color = color

                val tx = (target.x - originX).toFloat()
                val ty = (target.y - originY).toFloat()
                val endOffset = if (target.isWatchZone) (target.radiusPx + 14f) else 40f

                drawArrowSegment(
                    canvas, sx, sy, tx, ty, startOffset, endOffset,
                    p.shortCode(source), idx + 1, link.delayBeforeMs, isFocused, color
                )
            }
        }
    }

    private fun drawArrowSegment(
        canvas: Canvas,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        startOffset: Float,
        endOffset: Float,
        srcCode: String,
        stepNum: Int,
        delayMs: Int,
        showTag: Boolean,
        color: Int
    ) {
        val dist = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
        if (dist <= startOffset + endOffset + 8f) {
            canvas.drawLine(x1, y1, x2, y2, linePaint)
            return
        }

        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val sx = x1 + (cos(angle) * startOffset).toFloat()
        val sy = y1 + (sin(angle) * startOffset).toFloat()
        val ex = x2 - (cos(angle) * endOffset).toFloat()
        val ey = y2 - (sin(angle) * endOffset).toFloat()

        canvas.drawLine(sx, sy, ex, ey, linePaint)

        val arrowLen = 20.0
        val p1x = ex - arrowLen * cos(angle - 0.5)
        val p1y = ey - arrowLen * sin(angle - 0.5)
        val p2x = ex - arrowLen * cos(angle + 0.5)
        val p2y = ey - arrowLen * sin(angle + 0.5)

        val path = Path().apply {
            moveTo(ex, ey)
            lineTo(p1x.toFloat(), p1y.toFloat())
            lineTo(p2x.toFloat(), p2y.toFloat())
            close()
        }
        canvas.drawPath(path, arrowPaint)

        if (showTag && hypot((ex - sx).toDouble(), (ey - sy).toDouble()) > 110.0) {
            val mx = (sx + ex) / 2f
            val my = (sy + ey) / 2f
            val delayStr = when {
                delayMs <= 0 -> ""
                delayMs >= 1000 && delayMs % 1000 == 0 -> " • ${delayMs / 1000}s"
                delayMs >= 1000 -> " • ${String.format("%.1f", delayMs / 1000.0)}s"
                else -> " • ${delayMs}ms"
            }
            val label = "$srcCode #$stepNum$delayStr"
            val tw = stepPillTextPaint.measureText(label)
            val rx = tw / 2f + 11f
            val ry = 16f
            canvas.drawRoundRect(mx - rx, my - ry, mx + rx, my + ry, 13f, 13f, stepPillBgPaint)
            borderPaint.color = color
            canvas.drawRoundRect(mx - rx, my - ry, mx + rx, my + ry, 13f, 13f, borderPaint)
            val ty = my - (stepPillTextPaint.descent() + stepPillTextPaint.ascent()) / 2f
            canvas.drawText(label, mx, ty, stepPillTextPaint)
        }
    }
}
