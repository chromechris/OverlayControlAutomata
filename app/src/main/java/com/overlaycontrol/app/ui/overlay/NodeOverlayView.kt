package com.overlaycontrol.app.ui.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.overlaycontrol.app.model.NodeKind
import com.overlaycontrol.app.model.OverlayNode
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Renders either:
 *  - A Pixel Watcher circle (stroke strictly outside monitored radius so pixels inside r stay untouched!)
 *  - A Clicker crosshair pin (shows C1 / step badge and which Watcher(s) control it!)
 */
class NodeOverlayView(
    context: Context,
    val node: OverlayNode,
    private val onMoved: (newX: Int, newY: Int) -> Unit,
    private val onResized: (newRadiusPx: Int) -> Unit,
    private val onTapped: () -> Unit
) : View(context) {

    var isEditMode: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var isEngineRunning: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var isSelectedNode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var isRelatedToSelection: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var shortCode: String = "N1"
    var linkSummaryBadge: String = ""
    var centerBadgeText: String = ""
    var linkAccentColorHex: String? = null

    var showLabels: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    val paddingPx: Int = 62

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6EDF3")
        textSize = 22f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 13, 17, 23)
        style = Paint.Style.FILL
    }
    private val centerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val arcRect = RectF()
    private val badgeRect = RectF()

    private var dragging = false
    private var resizing = false
    private var startRawX = 0f
    private var startRawY = 0f
    private var startNodeX = 0
    private var startNodeY = 0
    private var startRadius = 0
    private var movedDistance = 0f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val now = System.currentTimeMillis()
        val isFlashing = now < node.flashUntilMs

        // Gently dim unrelated nodes while editing so selected Watcher + its Clickers pop clearly
        // (In locked/running mode, WindowManager.LayoutParams.alpha handles opacity cleanly <= 0.48f
        //  to satisfy Android's 0.80 untrusted-touch ceiling.)
        alpha = if (isEditMode && !isRelatedToSelection && !isSelectedNode) {
            0.42f * parentAlphaBackup
        } else if (isEditMode) {
            parentAlphaBackup
        } else {
            1.0f
        }

        if (node.kind == NodeKind.WATCH_ZONE) {
            drawWatchZone(canvas, cx, cy, isFlashing)
        } else {
            drawClickerPin(canvas, cx, cy, isFlashing)
        }
    }

    var parentAlphaBackup: Float = 1.0f

    private fun drawWatchZone(canvas: Canvas, cx: Float, cy: Float, isFlashing: Boolean) {
        val ratio = if (isEngineRunning && node.changeThresholdPercent > 0) {
            (node.liveChangePercent / node.changeThresholdPercent).coerceIn(0.0, 1.0)
        } else 0.0

        val isCooldown = isEngineRunning && node.statusText == "Cooldown"

        // Clear semantic color states:
        //  - Disabled: dark dim gray
        //  - Not running (paused): neutral slate gray (sky-blue when selected for editing)
        //  - Triggered (flashing): bright green + expanding pulse halo
        //  - Approaching threshold (60%-99%) or Cooldown: amber
        //  - Running & watching (no change yet): calm cyan
        val ringColor = when {
            !node.enabled -> COLOR_DISABLED
            isFlashing -> COLOR_TRIGGERED
            !isEngineRunning -> if (isSelectedNode) COLOR_SELECTED_EDIT else COLOR_PAUSED
            isCooldown || ratio >= 0.6 -> COLOR_AMBER
            else -> COLOR_WATCHING
        }

        val strokeW = if (isSelectedNode || isFlashing) 7f else 5f
        // Draw strictly OUTSIDE node.radiusPx so pixels inside r are never polluted
        val drawR = node.radiusPx + strokeW * 0.5f + 2f

        if (isEditMode) {
            fillPaint.color = Color.argb(
                if (isSelectedNode) 42 else 22,
                Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor)
            )
            canvas.drawCircle(cx, cy, drawR, fillPaint)

            // Draw glowing silhouette of detected foreground shape/path (Edit Mode only — 0 pixels inside while running!)
            val pts = node.shapePreviewPoints
            if (node.useShapeMask && pts != null && pts.isNotEmpty()) {
                fillPaint.color = Color.argb(175, 0, 255, 136)
                val dotSize = (node.radiusPx / 48f).coerceIn(2.6f, 6.5f)
                var i = 0
                while (i + 1 < pts.size) {
                    val px = cx + pts[i] * node.radiusPx
                    val py = cy + pts[i + 1] * node.radiusPx
                    canvas.drawCircle(px, py, dotSize, fillPaint)
                    i += 2
                }
            }
        }

        if (isFlashing) {
            strokePaint.color = Color.argb(210, Color.red(COLOR_TRIGGERED), Color.green(COLOR_TRIGGERED), Color.blue(COLOR_TRIGGERED))
            strokePaint.strokeWidth = 9f
            canvas.drawCircle(cx, cy, drawR + 18f, strokePaint)
        }

        strokePaint.color = ringColor
        strokePaint.strokeWidth = strokeW
        canvas.drawCircle(cx, cy, drawR, strokePaint)

        // Outer live progress arc showing Δ% relative to Trigger %
        if (isEngineRunning && ratio > 0.01) {
            val arcR = drawR + 11f
            arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
            arcPaint.color = if (isFlashing) COLOR_TRIGGERED else ringColor
            arcPaint.strokeWidth = 6.5f
            canvas.drawArc(arcRect, -90f, (ratio * 359.0).toFloat(), false, arcPaint)
        }

        // ZERO pixels drawn inside radiusPx when locked/running (prevents self-triggering!)
        if (isEditMode) {
            fillPaint.color = Color.argb(225, Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor))
            canvas.drawCircle(cx, cy, 8f, fillPaint)
        } else if (node.linkedClickers.isEmpty() && node.tapCenterIfNoLinks) {
            val tickInner = drawR + 5f
            val tickOuter = drawR + 16f
            strokePaint.color = Color.argb(190, Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor))
            strokePaint.strokeWidth = 3.5f
            canvas.drawLine(cx - tickOuter, cy, cx - tickInner, cy, strokePaint)
            canvas.drawLine(cx + tickInner, cy, cx + tickOuter, cy, strokePaint)
            canvas.drawLine(cx, cy - tickOuter, cx, cy - tickInner, strokePaint)
            canvas.drawLine(cx, cy + tickInner, cx, cy + tickOuter, strokePaint)
        }

        // Right-edge resize thumb handle (Edit Mode)
        if (isEditMode) {
            val hx = cx + drawR
            val hy = cy
            fillPaint.color = ringColor
            canvas.drawCircle(hx, hy, 22f, fillPaint)
            strokePaint.color = Color.BLACK
            strokePaint.strokeWidth = 3.5f
            canvas.drawCircle(hx, hy, 22f, strokePaint)
            canvas.drawLine(hx - 9f, hy, hx + 9f, hy, strokePaint)
            canvas.drawLine(hx - 9f, hy, hx - 4f, hy - 5f, strokePaint)
            canvas.drawLine(hx - 9f, hy, hx - 4f, hy + 5f, strokePaint)
            canvas.drawLine(hx + 9f, hy, hx + 4f, hy - 5f, strokePaint)
            canvas.drawLine(hx + 9f, hy, hx + 4f, hy + 5f, strokePaint)
        }

        if (showLabels) {
            val statePart = when {
                !node.enabled -> "OFF"
                isFlashing -> "TRIG!"
                !isEngineRunning -> "PAUSED ≥${OverlayNode.formatPct(node.changeThresholdPercent)}%"
                isCooldown -> "COOL Δ${String.format("%.1f", node.liveChangePercent)}%"
                else -> "Δ${String.format("%.1f", node.liveChangePercent)}%/${OverlayNode.formatPct(node.changeThresholdPercent)}%"
            }
            val label = if (linkSummaryBadge.isNotEmpty()) {
                "$shortCode • $statePart • $linkSummaryBadge"
            } else {
                "$shortCode • $statePart"
            }
            drawBadge(canvas, cx, cy - drawR - 20f, label, ringColor)
        }
    }

    private fun drawClickerPin(canvas: Canvas, cx: Float, cy: Float, isFlashing: Boolean) {
        val color = when {
            !node.enabled -> COLOR_DISABLED
            isFlashing -> COLOR_TRIGGERED
            !isEngineRunning -> if (isSelectedNode) COLOR_SELECTED_EDIT else COLOR_PAUSED
            else -> COLOR_WATCHING
        }
        val r = if (isFlashing) 44f else if (isSelectedNode) 36f else 32f

        if (isEditMode) {
            fillPaint.color = Color.argb(
                if (isSelectedNode) 72 else 46,
                Color.red(color), Color.green(color), Color.blue(color)
            )
            canvas.drawCircle(cx, cy, r, fillPaint)
        }

        if (isFlashing) {
            strokePaint.color = Color.argb(210, Color.red(COLOR_TRIGGERED), Color.green(COLOR_TRIGGERED), Color.blue(COLOR_TRIGGERED))
            strokePaint.strokeWidth = 8f
            canvas.drawCircle(cx, cy, r + 14f, strokePaint)
        }

        strokePaint.color = color
        strokePaint.strokeWidth = if (isSelectedNode || isFlashing) 7f else 5f
        canvas.drawCircle(cx, cy, r, strokePaint)

        val tick = r + 14f
        canvas.drawLine(cx - tick, cy, cx - r + 4f, cy, strokePaint)
        canvas.drawLine(cx + r - 4f, cy, cx + tick, cy, strokePaint)
        canvas.drawLine(cx, cy - tick, cx, cy - r + 4f, strokePaint)
        canvas.drawLine(cx, cy + r - 4f, cx, cy + tick, strokePaint)

        fillPaint.color = Color.argb(235, 13, 17, 23)
        canvas.drawCircle(cx, cy, 22f, fillPaint)
        val inside = when {
            isFlashing -> "TAP!"
            else -> centerBadgeText.ifEmpty { shortCode }
        }
        val textY = cy - (centerTextPaint.descent() + centerTextPaint.ascent()) / 2f
        canvas.drawText(inside, cx, textY, centerTextPaint)

        if (showLabels) {
            val label = when {
                isFlashing -> "$shortCode · TAP!"
                !node.enabled -> "$shortCode · OFF"
                !isEngineRunning -> if (linkSummaryBadge.isNotEmpty()) "$shortCode · $linkSummaryBadge" else "$shortCode · PAUSED"
                else -> if (linkSummaryBadge.isNotEmpty()) "$shortCode · $linkSummaryBadge" else "$shortCode · ARMED"
            }
            drawBadge(canvas, cx, cy - r - 14f, label, color)
        }
    }

    companion object {
        private val COLOR_DISABLED = Color.parseColor("#475569")      // Dim gray (OFF)
        private val COLOR_PAUSED = Color.parseColor("#94A3B8")        // Neutral slate (not running)
        private val COLOR_SELECTED_EDIT = Color.parseColor("#38BDF8") // Sky blue (selected while editing)
        private val COLOR_WATCHING = Color.parseColor("#22D3EE")      // Cyan (running, armed/waiting)
        private val COLOR_AMBER = Color.parseColor("#F59E0B")         // Amber (approaching threshold / cooldown)
        private val COLOR_TRIGGERED = Color.parseColor("#22C55E")     // Vivid green (triggered / tapping!)
    }

    private fun drawBadge(canvas: Canvas, cx: Float, bottomY: Float, text: String, borderColor: Int) {
        val textW = textPaint.measureText(text)
        val padX = 14f
        val padY = 8f
        val h = textPaint.textSize + padY * 1.4f
        val left = (cx - textW / 2f - padX).coerceAtLeast(4f)
        val right = (cx + textW / 2f + padX).coerceAtMost(width - 4f)
        val top = (bottomY - h).coerceAtLeast(4f)
        val bottom = top + h

        badgeRect.set(left, top, right, bottom)
        canvas.drawRoundRect(badgeRect, 11f, 11f, badgeBgPaint)
        strokePaint.color = Color.argb(if (isSelectedNode) 250 else 170, Color.red(borderColor), Color.green(borderColor), Color.blue(borderColor))
        strokePaint.strokeWidth = if (isSelectedNode) 2.8f else 1.8f
        canvas.drawRoundRect(badgeRect, 11f, 11f, strokePaint)

        val textY = top + h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(text, (left + right) / 2f, textY, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEditMode) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startRawX = event.rawX
                startRawY = event.rawY
                startNodeX = node.x
                startNodeY = node.y
                startRadius = node.radiusPx
                movedDistance = 0f

                if (node.kind == NodeKind.WATCH_ZONE) {
                    val cx = width / 2f
                    val cy = height / 2f
                    val drawR = node.radiusPx + 5f
                    val handleDist = hypot((event.x - (cx + drawR)).toDouble(), (event.y - cy).toDouble())
                    if (handleDist <= 58.0) {
                        resizing = true
                        dragging = false
                        return true
                    }
                }

                dragging = true
                resizing = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - startRawX
                val dy = event.rawY - startRawY
                movedDistance = maxOf(movedDistance, hypot(dx.toDouble(), dy.toDouble()).toFloat())

                if (resizing) {
                    val newR = (startRadius + dx.toInt()).coerceIn(24, 520)
                    if (newR != node.radiusPx) {
                        onResized(newR)
                    }
                    return true
                }

                if (dragging && movedDistance > 4f) {
                    onMoved(startNodeX + dx.toInt(), startNodeY + dy.toInt())
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasTap = movedDistance < 12f && abs(event.rawX - startRawX) < 12f && abs(event.rawY - startRawY) < 12f
                dragging = false
                resizing = false
                if (wasTap) {
                    onTapped()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
