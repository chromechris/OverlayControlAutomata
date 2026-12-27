package com.overlaycontrol.app.ui.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.overlaycontrol.app.engine.VisualMatchResult
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive screenshot canvas allowing the user to:
 *  - Draw, move, and resize a trigger bounding box around any on-screen button/element
 *  - Drag a tap / long-press target crosshair
 *  - Drag a slide/swipe START -> END arrow directly on the screenshot
 *  - Preview the learned structural edge focus map and test-match detections
 */
class VisualAnnotatorView(context: Context) : View(context) {

    enum class EditTool {
        BOX,
        TAP_TARGET,
        SLIDE_ARROW
    }

    var screenshot: Bitmap? = null
        set(value) {
            field = value
            computeImageRect()
            invalidate()
        }

    var editTool: EditTool = EditTool.BOX
        set(value) {
            field = value
            invalidate()
        }

    var isNegativeBoxMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var showEdgePreview: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var edgePreviewBitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    var showSearchMargin: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var searchMarginPx: Int = 160
        set(value) {
            field = value
            invalidate()
        }

    var testMatchResult: VisualMatchResult? = null
        set(value) {
            field = value
            invalidate()
        }

    // Stored in real screenshot pixel coordinates
    val triggerRect = RectF(320f, 760f, 760f, 940f)
    val tapPoint = PointF(540f, 850f)
    val slideStart = PointF(380f, 850f)
    val slideEnd = PointF(700f, 850f)

    var onBoxChanged: (() -> Unit)? = null
    var onActionGeometryChanged: (() -> Unit)? = null

    private val imageRect = RectF()
    private val tempRect = RectF()

    private val scrimPaint = Paint().apply {
        color = Color.argb(150, 5, 9, 16)
        style = Paint.Style.FILL
    }
    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val searchDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(135, 56, 189, 248)
        pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.parseColor("#0D1117")
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FACC15")
    }
    private val arrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FACC15")
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(230, 13, 17, 23)
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 28f
        isFakeBoldText = true
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private val arrowPath = Path()

    private enum class DragMode {
        NONE, DRAW_NEW, MOVE_BOX, RESIZE_TL, RESIZE_TR, RESIZE_BL, RESIZE_BR,
        MOVE_TAP, MOVE_SLIDE_START, MOVE_SLIDE_END
    }

    private var dragMode = DragMode.NONE
    private var downImgX = 0f
    private var downImgY = 0f
    private var startBox = RectF()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeImageRect()
    }

    private fun computeImageRect() {
        val bmp = screenshot ?: return
        if (width <= 0 || height <= 0) return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val scale = min(vw / bw, vh / bh)
        val dw = bw * scale
        val dh = bh * scale
        val left = (vw - dw) * 0.5f
        val top = (vh - dh) * 0.5f
        imageRect.set(left, top, left + dw, top + dh)
    }

    private fun imgToViewX(ix: Float): Float {
        val bmp = screenshot ?: return ix
        return imageRect.left + (ix / bmp.width.coerceAtLeast(1)) * imageRect.width()
    }

    private fun imgToViewY(iy: Float): Float {
        val bmp = screenshot ?: return iy
        return imageRect.top + (iy / bmp.height.coerceAtLeast(1)) * imageRect.height()
    }

    private fun viewToImgX(vx: Float): Float {
        val bmp = screenshot ?: return vx
        if (imageRect.width() <= 0f) return 0f
        return ((vx - imageRect.left) / imageRect.width() * bmp.width).coerceIn(0f, bmp.width.toFloat())
    }

    private fun viewToImgY(vy: Float): Float {
        val bmp = screenshot ?: return vy
        if (imageRect.height() <= 0f) return 0f
        return ((vy - imageRect.top) / imageRect.height() * bmp.height).coerceIn(0f, bmp.height.toFloat())
    }

    fun centerTapOnBox() {
        tapPoint.set(triggerRect.centerX(), triggerRect.centerY())
        onActionGeometryChanged?.invoke()
        invalidate()
    }

    fun centerSlideOnBox() {
        val cx = triggerRect.centerX()
        val cy = triggerRect.centerY()
        val halfSpan = max(80f, triggerRect.width() * 0.48f)
        val bmpW = screenshot?.width?.toFloat() ?: 1080f
        slideStart.set((cx - halfSpan).coerceIn(20f, bmpW - 20f), cy)
        slideEnd.set((cx + halfSpan).coerceIn(20f, bmpW - 20f), cy)
        onActionGeometryChanged?.invoke()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.parseColor("#0B0F14"))
        val bmp = screenshot ?: return
        if (imageRect.isEmpty) computeImageRect()

        // 1. Screenshot
        canvas.drawBitmap(bmp, null, imageRect, null)

        // Mapped trigger rectangle
        val vl = imgToViewX(triggerRect.left)
        val vt = imgToViewY(triggerRect.top)
        val vr = imgToViewX(triggerRect.right)
        val vb = imgToViewY(triggerRect.bottom)

        // 2. Dark scrim outside trigger box (4 strips so inside stays 100% crisp)
        canvas.drawRect(imageRect.left, imageRect.top, imageRect.right, vt, scrimPaint)
        canvas.drawRect(imageRect.left, vb, imageRect.right, imageRect.bottom, scrimPaint)
        canvas.drawRect(imageRect.left, vt, vl, vb, scrimPaint)
        canvas.drawRect(vr, vt, imageRect.right, vb, scrimPaint)

        // 3. Optional search margin preview
        if (showSearchMargin && editTool == EditTool.BOX) {
            val sl = imgToViewX((triggerRect.left - searchMarginPx).coerceAtLeast(0f))
            val st = imgToViewY((triggerRect.top - searchMarginPx).coerceAtLeast(0f))
            val sr = imgToViewX((triggerRect.right + searchMarginPx).coerceAtMost(bmp.width.toFloat()))
            val sb = imgToViewY((triggerRect.bottom + searchMarginPx).coerceAtMost(bmp.height.toFloat()))
            canvas.drawRect(sl, st, sr, sb, searchDashPaint)
        }

        // 4. Optional learned edge focus preview inside box
        if (showEdgePreview) {
            edgePreviewBitmap?.let { edgeBmp ->
                tempRect.set(vl, vt, vr, vb)
                canvas.drawBitmap(edgeBmp, null, tempRect, null)
            }
        }

        // 5. Trigger box border & corner handles
        val boxColor = if (isNegativeBoxMode) Color.parseColor("#EF4444") else Color.parseColor("#22D3EE")
        boxStrokePaint.color = boxColor
        boxStrokePaint.strokeWidth = if (editTool == EditTool.BOX) 6f else 4f
        canvas.drawRect(vl, vt, vr, vb, boxStrokePaint)

        if (editTool == EditTool.BOX) {
            drawHandle(canvas, vl, vt, boxColor)
            drawHandle(canvas, vr, vt, boxColor)
            drawHandle(canvas, vl, vb, boxColor)
            drawHandle(canvas, vr, vb, boxColor)
            val label = if (isNegativeBoxMode) "NOT THIS (IGNORE)" else "TRIGGER AREA"
            drawTag(canvas, (vl + vr) * 0.5f, (vt - 18f).coerceAtLeast(46f), label, boxColor)
        }

        // 6. Action target overlay
        if (editTool == EditTool.TAP_TARGET) {
            val tx = imgToViewX(tapPoint.x)
            val ty = imgToViewY(tapPoint.y)
            val color = Color.parseColor("#22C55E")
            boxStrokePaint.color = color
            boxStrokePaint.strokeWidth = 6f
            canvas.drawCircle(tx, ty, 34f, boxStrokePaint)
            canvas.drawLine(tx - 50f, ty, tx + 50f, ty, boxStrokePaint)
            canvas.drawLine(tx, ty - 50f, tx, ty + 50f, boxStrokePaint)
            handleFillPaint.color = Color.argb(110, 34, 197, 94)
            canvas.drawCircle(tx, ty, 34f, handleFillPaint)
            drawTag(canvas, tx, (ty - 52f).coerceAtLeast(46f), "TAP HERE", color)
        } else if (editTool == EditTool.SLIDE_ARROW) {
            val sx = imgToViewX(slideStart.x)
            val sy = imgToViewY(slideStart.y)
            val ex = imgToViewX(slideEnd.x)
            val ey = imgToViewY(slideEnd.y)
            canvas.drawLine(sx, sy, ex, ey, arrowPaint)
            drawArrowHead(canvas, sx, sy, ex, ey)
            drawHandle(canvas, sx, sy, Color.parseColor("#22C55E"), 24f)
            drawHandle(canvas, ex, ey, Color.parseColor("#EF4444"), 24f)
            drawTag(canvas, sx, (sy - 36f).coerceAtLeast(46f), "START", Color.parseColor("#22C55E"))
            drawTag(canvas, ex, (ey - 36f).coerceAtLeast(46f), "END", Color.parseColor("#EF4444"))
        }

        // 7. Test Match overlay box (if user ran Test Match)
        testMatchResult?.let { res ->
            val ml = imgToViewX(res.matchedX.toFloat())
            val mt = imgToViewY(res.matchedY.toFloat())
            val mr = imgToViewX((res.matchedX + res.matchedW).toFloat())
            val mb = imgToViewY((res.matchedY + res.matchedH).toFloat())
            val resColor = when {
                res.rejectedByNegative -> Color.parseColor("#EF4444")
                res.found -> Color.parseColor("#22C55E")
                else -> Color.parseColor("#F59E0B")
            }
            boxStrokePaint.color = resColor
            boxStrokePaint.strokeWidth = 7f
            canvas.drawRect(ml - 4f, mt - 4f, mr + 4f, mb + 4f, boxStrokePaint)
            val pct = (res.score * 100).toInt()
            val text = when {
                res.rejectedByNegative -> "IGNORED ($pct%)"
                res.found -> "MATCH $pct%"
                else -> "LOW $pct%"
            }
            drawTag(canvas, (ml + mr) * 0.5f, (mb + 44f).coerceAtMost(height - 16f), text, resColor)
        }
    }

    private fun drawHandle(canvas: Canvas, x: Float, y: Float, color: Int, radius: Float = 18f) {
        handleFillPaint.color = color
        canvas.drawCircle(x, y, radius, handleFillPaint)
        canvas.drawCircle(x, y, radius, handleStrokePaint)
    }

    private fun drawArrowHead(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float) {
        val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val len = 32f
        arrowPath.reset()
        arrowPath.moveTo(ex, ey)
        arrowPath.lineTo(
            (ex - len * cos(angle - 0.5)).toFloat(),
            (ey - len * sin(angle - 0.5)).toFloat()
        )
        arrowPath.lineTo(
            (ex - len * cos(angle + 0.5)).toFloat(),
            (ey - len * sin(angle + 0.5)).toFloat()
        )
        arrowPath.close()
        canvas.drawPath(arrowPath, arrowHeadPaint)
    }

    private fun drawTag(canvas: Canvas, cx: Float, bottomY: Float, text: String, borderColor: Int) {
        val tw = badgeTextPaint.measureText(text)
        val padX = 18f
        val h = badgeTextPaint.textSize + 18f
        val l = (cx - tw / 2f - padX).coerceAtLeast(8f)
        val r = (cx + tw / 2f + padX).coerceAtMost(width - 8f)
        val t = (bottomY - h).coerceAtLeast(8f)
        tempRect.set(l, t, r, t + h)
        canvas.drawRoundRect(tempRect, 12f, 12f, badgeBgPaint)
        boxStrokePaint.color = borderColor
        boxStrokePaint.strokeWidth = 2.5f
        canvas.drawRoundRect(tempRect, 12f, 12f, boxStrokePaint)
        val ty = t + h / 2f - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
        canvas.drawText(text, (l + r) * 0.5f, ty, badgeTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val bmp = screenshot ?: return false
        val ix = viewToImgX(event.x)
        val iy = viewToImgY(event.y)
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downImgX = ix
                downImgY = iy
                startBox.set(triggerRect)

                dragMode = when (editTool) {
                    EditTool.TAP_TARGET -> {
                        tapPoint.set(ix, iy)
                        onActionGeometryChanged?.invoke()
                        invalidate()
                        DragMode.MOVE_TAP
                    }
                    EditTool.SLIDE_ARROW -> {
                        val ds = hypot((event.x - imgToViewX(slideStart.x)).toDouble(), (event.y - imgToViewY(slideStart.y)).toDouble())
                        val de = hypot((event.x - imgToViewX(slideEnd.x)).toDouble(), (event.y - imgToViewY(slideEnd.y)).toDouble())
                        when {
                            ds < 70.0 && ds <= de -> DragMode.MOVE_SLIDE_START
                            de < 70.0 -> DragMode.MOVE_SLIDE_END
                            else -> {
                                slideStart.set(ix, iy)
                                slideEnd.set(ix, iy)
                                DragMode.MOVE_SLIDE_END
                            }
                        }
                    }
                    EditTool.BOX -> {
                        val vl = imgToViewX(triggerRect.left)
                        val vt = imgToViewY(triggerRect.top)
                        val vr = imgToViewX(triggerRect.right)
                        val vb = imgToViewY(triggerRect.bottom)
                        val grab = 62.0
                        when {
                            hypot((event.x - vl).toDouble(), (event.y - vt).toDouble()) < grab -> DragMode.RESIZE_TL
                            hypot((event.x - vr).toDouble(), (event.y - vt).toDouble()) < grab -> DragMode.RESIZE_TR
                            hypot((event.x - vl).toDouble(), (event.y - vb).toDouble()) < grab -> DragMode.RESIZE_BL
                            hypot((event.x - vr).toDouble(), (event.y - vb).toDouble()) < grab -> DragMode.RESIZE_BR
                            event.x in vl..vr && event.y in vt..vb -> DragMode.MOVE_BOX
                            else -> DragMode.DRAW_NEW
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ix - downImgX
                val dy = iy - downImgY
                val minSide = 48f
                when (dragMode) {
                    DragMode.MOVE_TAP -> {
                        tapPoint.set(ix, iy)
                        onActionGeometryChanged?.invoke()
                    }
                    DragMode.MOVE_SLIDE_START -> {
                        slideStart.set(ix, iy)
                        onActionGeometryChanged?.invoke()
                    }
                    DragMode.MOVE_SLIDE_END -> {
                        slideEnd.set(ix, iy)
                        onActionGeometryChanged?.invoke()
                    }
                    DragMode.MOVE_BOX -> {
                        val w = startBox.width()
                        val h = startBox.height()
                        val nx = (startBox.left + dx).coerceIn(0f, max(0f, bw - w))
                        val ny = (startBox.top + dy).coerceIn(0f, max(0f, bh - h))
                        triggerRect.set(nx, ny, nx + w, ny + h)
                        testMatchResult = null
                    }
                    DragMode.RESIZE_TL -> {
                        triggerRect.left = ix.coerceIn(0f, startBox.right - minSide)
                        triggerRect.top = iy.coerceIn(0f, startBox.bottom - minSide)
                        testMatchResult = null
                    }
                    DragMode.RESIZE_TR -> {
                        triggerRect.right = ix.coerceIn(startBox.left + minSide, bw)
                        triggerRect.top = iy.coerceIn(0f, startBox.bottom - minSide)
                        testMatchResult = null
                    }
                    DragMode.RESIZE_BL -> {
                        triggerRect.left = ix.coerceIn(0f, startBox.right - minSide)
                        triggerRect.bottom = iy.coerceIn(startBox.top + minSide, bh)
                        testMatchResult = null
                    }
                    DragMode.RESIZE_BR -> {
                        triggerRect.right = ix.coerceIn(startBox.left + minSide, bw)
                        triggerRect.bottom = iy.coerceIn(startBox.top + minSide, bh)
                        testMatchResult = null
                    }
                    DragMode.DRAW_NEW -> {
                        if (abs(dx) > 12f || abs(dy) > 12f) {
                            val l = min(downImgX, ix)
                            val t = min(downImgY, iy)
                            val r = max(downImgX, ix)
                            val b = max(downImgY, iy)
                            triggerRect.set(l, t, r, b)
                            testMatchResult = null
                        }
                    }
                    DragMode.NONE -> {}
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode == DragMode.DRAW_NEW ||
                    dragMode == DragMode.MOVE_BOX ||
                    dragMode == DragMode.RESIZE_TL ||
                    dragMode == DragMode.RESIZE_TR ||
                    dragMode == DragMode.RESIZE_BL ||
                    dragMode == DragMode.RESIZE_BR
                ) {
                    if (triggerRect.width() < 48f) {
                        val cx = triggerRect.centerX()
                        triggerRect.left = (cx - 48f).coerceAtLeast(0f)
                        triggerRect.right = (cx + 48f).coerceAtMost(bw)
                    }
                    if (triggerRect.height() < 48f) {
                        val cy = triggerRect.centerY()
                        triggerRect.top = (cy - 48f).coerceAtLeast(0f)
                        triggerRect.bottom = (cy + 48f).coerceAtMost(bh)
                    }
                    onBoxChanged?.invoke()
                }
                dragMode = DragMode.NONE
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
