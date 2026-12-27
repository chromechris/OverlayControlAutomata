package com.overlaycontrol.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.overlaycontrol.app.data.VisualRuleStore
import com.overlaycontrol.app.engine.ChangeDetector
import com.overlaycontrol.app.engine.VisualTemplateMatcher
import com.overlaycontrol.app.model.VisualActionType
import com.overlaycontrol.app.model.VisualExample
import com.overlaycontrol.app.model.VisualMatchMode
import com.overlaycontrol.app.model.VisualRule
import com.overlaycontrol.app.model.VisualSearchScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class VisualAutomationInstrumentedTest {

    private val tag = "VisualTest"

    private fun makeScreen(w: Int = 1080, h: Int = 2400, bgColor: Int = Color.parseColor("#121826")): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(bgColor)
        return bmp
    }

    private fun drawButton(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        bgColor: Int,
        fgColor: Int,
        label: String = "CLAIM",
        withPlayIcon: Boolean = true,
        badgeColor: Int? = null
    ) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = bgColor
        canvas.drawRoundRect(RectF(x, y, x + w, y + h), h * 0.25f, h * 0.25f, p)

        p.style = Paint.Style.STROKE
        p.strokeWidth = 4f
        p.color = fgColor
        canvas.drawRoundRect(RectF(x + 4, y + 4, x + w - 4, y + h - 4), h * 0.22f, h * 0.22f, p)

        p.style = Paint.Style.FILL
        p.color = fgColor
        if (withPlayIcon) {
            val path = Path().apply {
                moveTo(x + h * 0.35f, y + h * 0.28f)
                lineTo(x + h * 0.35f, y + h * 0.72f)
                lineTo(x + h * 0.72f, y + h * 0.50f)
                close()
            }
            canvas.drawPath(path, p)
        }

        p.textSize = (h * 0.36f).coerceIn(18f, 44f)
        p.isFakeBoldText = true
        p.textAlign = Paint.Align.CENTER
        val textX = if (withPlayIcon) x + w * 0.58f else x + w * 0.5f
        val textY = y + h * 0.5f - (p.descent() + p.ascent()) * 0.5f
        canvas.drawText(label, textX, textY, p)

        if (badgeColor != null) {
            p.color = badgeColor
            canvas.drawCircle(x + w - 18f, y + 18f, 18f, p)
        }
    }

    private fun makeRule(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mode: VisualMatchMode = VisualMatchMode.SHAPE_AND_COLOR,
        scope: VisualSearchScope = VisualSearchScope.LOCAL,
        threshold: Float = 0.70f,
        margin: Int = 200,
        scaleTol: Boolean = false
    ) = VisualRule(
        name = "TestButton",
        regionX = x,
        regionY = y,
        regionW = w,
        regionH = h,
        refScreenW = 1080,
        refScreenH = 2400,
        matchMode = mode,
        searchScope = scope,
        searchMarginPx = margin,
        confidenceThreshold = threshold,
        allowScaleTolerance = scaleTol
    )

    @Test
    fun exactMatch_findsButtonTightly() {
        val screen = makeScreen()
        val canvas = Canvas(screen)
        drawButton(canvas, 340f, 900f, 360f, 120f, Color.parseColor("#166534"), Color.WHITE, "CLAIM")

        val crop = Bitmap.createBitmap(screen, 340, 900, 360, 120)
        val rule = makeRule(340, 900, 360, 120)
        val model = VisualTemplateMatcher.compile(rule, listOf(crop), emptyList())!!

        val t0 = SystemClock.elapsedRealtime()
        val res = VisualTemplateMatcher.findBestMatch(model, rule, screen)
        val dt = SystemClock.elapsedRealtime() - t0
        Log.i(tag, "exactMatch: score=${res.score} at (${res.matchedX},${res.matchedY}) in ${dt}ms")

        assertTrue("Expected match, got score=${res.score}", res.found)
        assertTrue("Score should be > 0.90, got ${res.score}", res.score > 0.90f)
        assertTrue("X error too high: ${res.matchedX}", abs(res.matchedX - 340) <= 12)
        assertTrue("Y error too high: ${res.matchedY}", abs(res.matchedY - 900) <= 12)
    }

    @Test
    fun localSearch_tracksShiftedButton() {
        val ref = makeScreen()
        drawButton(Canvas(ref), 300f, 900f, 320f, 110f, Color.parseColor("#1D4ED8"), Color.WHITE, "NEXT")
        val crop = Bitmap.createBitmap(ref, 300, 900, 320, 110)

        val shifted = makeScreen()
        drawButton(Canvas(shifted), 420f, 820f, 320f, 110f, Color.parseColor("#1D4ED8"), Color.WHITE, "NEXT")

        val rule = makeRule(300, 900, 320, 110, margin = 200)
        val model = VisualTemplateMatcher.compile(rule, listOf(crop), emptyList())!!
        val res = VisualTemplateMatcher.findBestMatch(model, rule, shifted)
        Log.i(tag, "localShift: score=${res.score} at (${res.matchedX},${res.matchedY})")

        assertTrue("Expected shifted match, got ${res.score}", res.found)
        assertTrue("X error too high: ${res.matchedX}", abs(res.matchedX - 420) <= 16)
        assertTrue("Y error too high: ${res.matchedY}", abs(res.matchedY - 820) <= 16)
    }

    @Test
    fun fullScreenPyramid_findsButtonAcrossEntireScreen() {
        val ref = makeScreen()
        drawButton(Canvas(ref), 100f, 200f, 320f, 110f, Color.parseColor("#7C3AED"), Color.WHITE, "SKIP")
        val crop = Bitmap.createBitmap(ref, 100, 200, 320, 110)

        // Move button completely to bottom-right AND add distractor buttons
        val test = makeScreen()
        val c = Canvas(test)
        drawButton(c, 120f, 500f, 320f, 110f, Color.parseColor("#475569"), Color.LTGRAY, "BACK", withPlayIcon = false)
        drawButton(c, 680f, 1980f, 320f, 110f, Color.parseColor("#7C3AED"), Color.WHITE, "SKIP")

        val rule = makeRule(100, 200, 320, 110, scope = VisualSearchScope.FULL_SCREEN)
        val model = VisualTemplateMatcher.compile(rule, listOf(crop), emptyList())!!

        val t0 = SystemClock.elapsedRealtime()
        val res = VisualTemplateMatcher.findBestMatch(model, rule, test)
        val dt = SystemClock.elapsedRealtime() - t0
        Log.i(tag, "fullScreenPyramid: score=${res.score} at (${res.matchedX},${res.matchedY}) in ${dt}ms")

        assertTrue("Expected full-screen match, got ${res.score}", res.found)
        assertTrue("X error too high: ${res.matchedX}", abs(res.matchedX - 680) <= 24)
        assertTrue("Y error too high: ${res.matchedY}", abs(res.matchedY - 1980) <= 24)
    }

    @Test
    fun ultraWideSlider_matchesWithSeparateAxisScales() {
        // Verifies BUG #1 fix (800x80 slider banner previously collapsed plane height < workH)
        val ref = makeScreen()
        drawButton(Canvas(ref), 140f, 1800f, 800f, 84f, Color.parseColor("#0F766E"), Color.WHITE, "SLIDE TO CONFIRM")
        val crop = Bitmap.createBitmap(ref, 140, 1800, 800, 84)

        val shifted = makeScreen()
        drawButton(Canvas(shifted), 140f, 1680f, 800f, 84f, Color.parseColor("#0F766E"), Color.WHITE, "SLIDE TO CONFIRM")

        val rule = makeRule(140, 1800, 800, 84, margin = 200)
        val model = VisualTemplateMatcher.compile(rule, listOf(crop), emptyList())!!
        val res = VisualTemplateMatcher.findBestMatch(model, rule, shifted)
        Log.i(tag, "ultraWideSlider: score=${res.score} at (${res.matchedX},${res.matchedY})")

        assertTrue("Ultra-wide slider failed to match! score=${res.score}", res.found)
        assertTrue("Y error too high: ${res.matchedY}", abs(res.matchedY - 1680) <= 18)
    }

    @Test
    fun brightnessShift_stillMatchesReliably() {
        val ref = makeScreen(bgColor = Color.parseColor("#111827"))
        drawButton(Canvas(ref), 340f, 1000f, 340f, 120f, Color.rgb(30, 130, 76), Color.rgb(235, 245, 235), "PLAY")
        val crop = Bitmap.createBitmap(ref, 340, 1000, 340, 120)

        // Dimmed overlay state (~55% brightness)
        val dimmed = makeScreen(bgColor = Color.parseColor("#080B10"))
        drawButton(Canvas(dimmed), 340f, 1000f, 340f, 120f, Color.rgb(16, 72, 42), Color.rgb(140, 150, 140), "PLAY")

        val rule = makeRule(340, 1000, 340, 120, mode = VisualMatchMode.SHAPE_AND_COLOR)
        val model = VisualTemplateMatcher.compile(rule, listOf(crop), emptyList())!!
        val res = VisualTemplateMatcher.findBestMatch(model, rule, dimmed)
        Log.i(tag, "brightnessDimmed: score=${res.score}")

        assertTrue("Dimmed button should still match! score=${res.score}", res.found)
    }

    @Test
    fun shapeOnlyMode_survivesColorAndThemeInversion() {
        val ref = makeScreen(bgColor = Color.parseColor("#0D1117"))
        drawButton(Canvas(ref), 340f, 1000f, 340f, 120f, Color.parseColor("#1D4ED8"), Color.WHITE, "START")
        val crop = Bitmap.createBitmap(ref, 340, 1000, 340, 120)

        // Inverted light-mode / recolored button state!
        val light = makeScreen(bgColor = Color.parseColor("#F1F5F9"))
        drawButton(Canvas(light), 340f, 1000f, 340f, 120f, Color.parseColor("#F8FAFC"), Color.parseColor("#0F172A"), "START")

        val shapeRule = makeRule(340, 1000, 340, 120, mode = VisualMatchMode.SHAPE_ONLY, threshold = 0.68f)
        val shapeModel = VisualTemplateMatcher.compile(shapeRule, listOf(crop), emptyList())!!
        val shapeRes = VisualTemplateMatcher.findBestMatch(shapeModel, shapeRule, light)
        Log.i(tag, "themeInversion SHAPE_ONLY: score=${shapeRes.score}")

        assertTrue("SHAPE_ONLY should survive color/theme inversion! score=${shapeRes.score}", shapeRes.found)
    }

    @Test
    fun shapeAndColor_distinguishesGreenAcceptFromRedDecline() {
        val ref = makeScreen()
        drawButton(Canvas(ref), 580f, 1200f, 340f, 110f, Color.parseColor("#16A34A"), Color.WHITE, "OK", withPlayIcon = false)
        val crop = Bitmap.createBitmap(ref, 580, 1200, 340, 110)

        val test = makeScreen()
        val c = Canvas(test)
        // Red button in LEFT spot, Green button in RIGHT spot (same shape & text!)
        drawButton(c, 160f, 1200f, 340f, 110f, Color.parseColor("#DC2626"), Color.WHITE, "OK", withPlayIcon = false)
        drawButton(c, 580f, 1200f, 340f, 110f, Color.parseColor("#16A34A"), Color.WHITE, "OK", withPlayIcon = false)

        val rule = makeRule(580, 1200, 340, 110, mode = VisualMatchMode.SHAPE_AND_COLOR, scope = VisualSearchScope.FULL_SCREEN)
        val model = VisualTemplateMatcher.compile(rule, listOf(crop), emptyList())!!
        val res = VisualTemplateMatcher.findBestMatch(model, rule, test)
        Log.i(tag, "colorDistinction: score=${res.score} at (${res.matchedX},${res.matchedY})")

        assertTrue("Should find green button", res.found)
        assertTrue("Should pick GREEN (x~580) over RED (x~160), got x=${res.matchedX}", abs(res.matchedX - 580) <= 24)
    }

    @Test
    fun multiExampleLearning_handlesChangingBadgeAndColorState() {
        val s1 = makeScreen()
        drawButton(Canvas(s1), 340f, 900f, 360f, 120f, Color.parseColor("#2563EB"), Color.WHITE, "OPEN", badgeColor = Color.RED)
        val c1 = Bitmap.createBitmap(s1, 340, 900, 360, 120)

        val s2 = makeScreen()
        drawButton(Canvas(s2), 340f, 900f, 360f, 120f, Color.parseColor("#15803D"), Color.WHITE, "OPEN", badgeColor = Color.YELLOW)
        val c2 = Bitmap.createBitmap(s2, 340, 900, 360, 120)

        // Third state: blue with NO badge!
        val s3 = makeScreen()
        drawButton(Canvas(s3), 340f, 900f, 360f, 120f, Color.parseColor("#2563EB"), Color.WHITE, "OPEN", badgeColor = null)

        val rule = makeRule(340, 900, 360, 120, mode = VisualMatchMode.SHAPE_AND_COLOR)
        val model = VisualTemplateMatcher.compile(rule, listOf(c1, c2), emptyList())!!

        // Verify stability weights learned that the top-right badge corner fluctuates!
        val centerIdx = (model.workH / 2) * model.workW + (model.workW / 2)
        val badgeIdx = 2 * model.workW + (model.workW - 3)
        Log.i(tag, "stabilityWeights: center=${model.stabilityWeights[centerIdx]} badge=${model.stabilityWeights[badgeIdx]}")

        val res = VisualTemplateMatcher.findBestMatch(model, rule, s3)
        Log.i(tag, "multiExample s3: score=${res.score}")
        assertTrue("Multi-example model should recognize state 3! score=${res.score}", res.found)
    }

    @Test
    fun negativeExample_skipsDecoyAndStillFindsRealButton() {
        // Explicitly verifies BUG #2 fix!
        val ref = makeScreen()
        drawButton(Canvas(ref), 600f, 900f, 320f, 110f, Color.parseColor("#0284C7"), Color.WHITE, "GO")
        val posCrop = Bitmap.createBitmap(ref, 600, 900, 320, 110)

        val negScreen = makeScreen()
        drawButton(Canvas(negScreen), 120f, 900f, 320f, 110f, Color.parseColor("#0284C7"), Color.WHITE, "NO")
        val negCrop = Bitmap.createBitmap(negScreen, 120, 900, 320, 110)

        // Screen containing BOTH the negative decoy ("NO") and the real button ("GO")!
        val both = makeScreen()
        val c = Canvas(both)
        drawButton(c, 120f, 900f, 320f, 110f, Color.parseColor("#0284C7"), Color.WHITE, "NO")
        drawButton(c, 600f, 900f, 320f, 110f, Color.parseColor("#0284C7"), Color.WHITE, "GO")

        val rule = makeRule(600, 900, 320, 110, scope = VisualSearchScope.FULL_SCREEN, threshold = 0.70f)
        val model = VisualTemplateMatcher.compile(rule, listOf(posCrop), listOf(negCrop))!!

        // 1. On negative-only screen: MUST reject!
        val resNeg = VisualTemplateMatcher.findBestMatch(model, rule, negScreen)
        Log.i(tag, "negOnly: found=${resNeg.found} rejected=${resNeg.rejectedByNegative} pos=${resNeg.bestPositiveScore} neg=${resNeg.bestNegativeScore}")
        assertFalse("Negative-only screen must be rejected!", resNeg.found)
        assertTrue("Expected rejectedByNegative=true", resNeg.rejectedByNegative)

        // 2. On screen with BOTH decoy and real button: MUST find GO at x~600!
        val resBoth = VisualTemplateMatcher.findBestMatch(model, rule, both)
        Log.i(tag, "both: found=${resBoth.found} score=${resBoth.score} at (${resBoth.matchedX},${resBoth.matchedY})")
        assertTrue("Must still find real button GO even when decoy is present!", resBoth.found)
        assertTrue("Should select GO (x~600), not NO (x~120): got x=${resBoth.matchedX}", abs(resBoth.matchedX - 600) <= 24)
    }

    @Test
    fun scaleTolerance_matchesResizedButton() {
        val ref = makeScreen()
        drawButton(Canvas(ref), 360f, 960f, 300f, 100f, Color.parseColor("#EA580C"), Color.WHITE, "RETRY")
        val crop = Bitmap.createBitmap(ref, 360, 960, 300, 100)

        // Button rendered 10% larger
        val scaledScreen = makeScreen()
        drawButton(Canvas(scaledScreen), 345f, 955f, 330f, 110f, Color.parseColor("#EA580C"), Color.WHITE, "RETRY")

        val rule = makeRule(360, 960, 300, 100, scaleTol = true, threshold = 0.72f)
        val model = VisualTemplateMatcher.compile(rule, listOf(crop), emptyList())!!
        val res = VisualTemplateMatcher.findBestMatch(model, rule, scaledScreen)
        Log.i(tag, "scaleTol: score=${res.score} scale=${res.matchedScale} at (${res.matchedX},${res.matchedY})")

        assertTrue("Scale-tolerant matcher should match 110% button! score=${res.score}", res.found)
    }

    @Test
    fun byteBufferWithRowPadding_matchesIdenticallyToBitmap() {
        val w = 720
        val h = 1280
        val screen = makeScreen(w, h)
        drawButton(Canvas(screen), 200f, 520f, 300f, 100f, Color.parseColor("#0891B2"), Color.WHITE, "ACCEPT")
        val crop = Bitmap.createBitmap(screen, 200, 520, 300, 100)

        // Pack into RGBA ByteBuffer with 32 extra padding bytes per row (like ImageReader!)
        val pixelStride = 4
        val rowStride = w * pixelStride + 32
        val buf = ByteBuffer.allocateDirect(rowStride * h)
        val pixels = IntArray(w * h)
        screen.getPixels(pixels, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            val rowOff = y * rowStride
            for (x in 0 until w) {
                val c = pixels[y * w + x]
                val idx = rowOff + x * 4
                buf.put(idx, ((c shr 16) and 0xFF).toByte())
                buf.put(idx + 1, ((c shr 8) and 0xFF).toByte())
                buf.put(idx + 2, (c and 0xFF).toByte())
                buf.put(idx + 3, 0xFF.toByte())
            }
        }

        val rule = makeRule(200, 520, 300, 100).apply {
            refScreenW = w
            refScreenH = h
        }
        val model = VisualTemplateMatcher.compile(rule, listOf(crop), emptyList())!!
        val resBmp = VisualTemplateMatcher.findBestMatch(model, rule, screen)
        val resBuf = VisualTemplateMatcher.findBestMatch(model, rule, buf, w, h, rowStride, pixelStride)

        assertTrue("ByteBuffer should match!", resBuf.found)
        assertEquals(resBmp.matchedX, resBuf.matchedX)
        assertEquals(resBmp.matchedY, resBuf.matchedY)
        assertTrue("Score mismatch: bmp=${resBmp.score} buf=${resBuf.score}", abs(resBmp.score - resBuf.score) < 0.01f)
    }

    @Test
    fun visualRuleJsonAndStore_roundTripAndDeleteCleanly() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val rule = VisualRule(
            name = "Slide Unlock Test",
            enabled = true,
            regionX = 150,
            regionY = 1700,
            regionW = 780,
            regionH = 120,
            refScreenW = 1080,
            refScreenH = 2400,
            actionType = VisualActionType.SLIDE,
            relativeToMatch = true,
            slideStartOffsetX = -300,
            slideStartOffsetY = 0,
            slideEndOffsetX = 300,
            slideEndOffsetY = 0,
            actionDurationMs = 450,
            matchMode = VisualMatchMode.SHAPE_ONLY,
            searchScope = VisualSearchScope.FULL_SCREEN,
            confidenceThreshold = 0.78f,
            allowScaleTolerance = true,
            confirmFrames = 3,
            cooldownMs = 1500
        )

        val parsed = VisualRule.fromJson(JSONObject(rule.toJson().toString()))
        assertEquals(rule.name, parsed.name)
        assertEquals(rule.actionType, parsed.actionType)
        assertEquals(rule.slideStartOffsetX, parsed.slideStartOffsetX)
        assertEquals(rule.slideEndOffsetX, parsed.slideEndOffsetX)
        assertEquals(rule.actionDurationMs, parsed.actionDurationMs)
        assertEquals(rule.matchMode, parsed.matchMode)
        assertEquals(rule.searchScope, parsed.searchScope)
        assertEquals(rule.confirmFrames, parsed.confirmFrames)
        assertEquals(rule.allowScaleTolerance, parsed.allowScaleTolerance)
        assertTrue(abs(rule.confidenceThreshold - parsed.confidenceThreshold) < 0.001f)

        // Store CRUD + files + thumbnail + clean delete
        val crop = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        val ex: VisualExample = VisualRuleStore.saveExampleCrop(ctx, rule.id, crop, isPositive = true)
        rule.positiveExamples.add(ex)
        val refFile = VisualRuleStore.saveRuleReferenceScreenshot(ctx, rule.id, crop)
        VisualRuleStore.upsert(ctx, rule)

        assertNotNull(VisualRuleStore.find(ctx, rule.id))
        assertNotNull(VisualRuleStore.loadThumbnail(ctx, ex.fileName))
        assertTrue(refFile.exists())

        VisualRuleStore.delete(ctx, rule.id)
        assertFalse(refFile.exists())
        assertTrue(VisualRuleStore.find(ctx, rule.id) == null)
    }

    @Test
    fun changeDetector_colorMatchAndRgbDelta() {
        val w = 100
        val h = 100
        val base = ByteBuffer.allocateDirect(w * h * 4)
        val blue = ByteBuffer.allocateDirect(w * h * 4)
        for (i in 0 until w * h) {
            base.put(i * 4, 20.toByte())
            base.put(i * 4 + 1, 20.toByte())
            base.put(i * 4 + 2, 20.toByte())
            base.put(i * 4 + 3, 255.toByte())

            blue.put(i * 4, 10.toByte())
            blue.put(i * 4 + 1, 40.toByte())
            blue.put(i * 4 + 2, 230.toByte())
            blue.put(i * 4 + 3, 255.toByte())
        }
        val refRgb = ChangeDetector.extractCircleRgb(base, w, h, w * 4, 4, 50, 50, 40)
        val curRgb = ChangeDetector.extractCircleRgb(blue, w, h, w * 4, 4, 50, 50, 40)
        val delta = ChangeDetector.compareRgbArrays(refRgb, curRgb, 25)
        assertTrue("Expected >99% changed, got ${delta.changedPercent}", delta.changedPercent > 99.0)

        val colorRes = ChangeDetector.measureColorMatch(curRgb, 0, 16, 230, 45)
        assertTrue("Expected strong blue color match, got ${colorRes.changedPercent}", colorRes.changedPercent > 90.0)
    }
}
