package com.overlaycontrol.app.engine

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class ChangeResult(
    val changedPercent: Double,
    val meanDelta: Double,
    val sampledPixels: Int,
    val changedPixels: Int
)

data class SampledCircle(
    val rgb: ByteArray,
    val normCoords: FloatArray, // pairs (nx, ny) in [-1..1] relative to (centerX, centerY) / radius
    val count: Int
)

data class ShapeMaskResult(
    val mask: BooleanArray,
    val maskPixelCount: Int,
    val coveragePercent: Double,
    val previewPoints: FloatArray, // normalized (nx, ny) pairs strictly for visual highlight
    val dominantShapeRgb: IntArray // [R, G, B] average color of the detected foreground shape
)

/**
 * Pure Kotlin circular-mask graphic change detector supporting:
 *  1) Baseline / Motion RGB delta comparison (optionally masked strictly to a detected shape!)
 *  2) Generalized Color Shade Match (HSV for chromatic colors + luminance for white/gray/black!)
 *  3) Auto Shape Mask segmentation (separates foreground icon/path from moving background!)
 */
object ChangeDetector {

    fun samplingStepForRadius(radius: Int): Int = when {
        radius > 260 -> 6
        radius > 170 -> 4
        radius > 110 -> 3
        radius > 70 -> 2
        else -> 1
    }

    /**
     * Extracts sampled RGB bytes + normalized positions strictly inside the circle (dx^2 + dy^2 <= r^2).
     */
    fun extractCircleSampled(
        buffer: ByteBuffer,
        frameWidth: Int,
        frameHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        centerX: Int,
        centerY: Int,
        radius: Int,
        step: Int = samplingStepForRadius(radius)
    ): SampledCircle {
        val minX = (centerX - radius).coerceAtLeast(0)
        val maxX = (centerX + radius).coerceAtMost(frameWidth - 1)
        val minY = (centerY - radius).coerceAtLeast(0)
        val maxY = (centerY + radius).coerceAtMost(frameHeight - 1)
        val r2 = radius.toLong() * radius.toLong()
        val invR = if (radius > 0) 1f / radius else 1f

        val maxCols = if (maxX >= minX) ((maxX - minX) / step) + 1 else 0
        val maxRows = if (maxY >= minY) ((maxY - minY) / step) + 1 else 0
        val maxCount = maxCols * maxRows
        val rgb = ByteArray(maxCount * 3)
        val coords = FloatArray(maxCount * 2)

        var count = 0
        var y = minY
        while (y <= maxY) {
            val dy = (y - centerY).toLong()
            val dy2 = dy * dy
            if (dy2 <= r2) {
                val rowBase = y * rowStride
                var x = minX
                while (x <= maxX) {
                    val dx = (x - centerX).toLong()
                    if (dx * dx + dy2 <= r2) {
                        val idx = rowBase + x * pixelStride
                        if (idx + 2 < buffer.limit()) {
                            val rgbBase = count * 3
                            rgb[rgbBase] = buffer.get(idx)
                            rgb[rgbBase + 1] = buffer.get(idx + 1)
                            rgb[rgbBase + 2] = buffer.get(idx + 2)
                            val cBase = count * 2
                            coords[cBase] = dx * invR
                            coords[cBase + 1] = dy * invR
                            count++
                        }
                    }
                    x += step
                }
            }
            y += step
        }

        val finalRgb = if (count * 3 == rgb.size) rgb else rgb.copyOf(count * 3)
        val finalCoords = if (count * 2 == coords.size) coords else coords.copyOf(count * 2)
        return SampledCircle(finalRgb, finalCoords, count)
    }

    /** Convenience wrapper for fast RGB-only extraction in the hot loop. */
    fun extractCircleRgb(
        buffer: ByteBuffer,
        frameWidth: Int,
        frameHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        centerX: Int,
        centerY: Int,
        radius: Int,
        step: Int = samplingStepForRadius(radius),
        reuse: ByteArray? = null
    ): ByteArray {
        val minX = (centerX - radius).coerceAtLeast(0)
        val maxX = (centerX + radius).coerceAtMost(frameWidth - 1)
        val minY = (centerY - radius).coerceAtLeast(0)
        val maxY = (centerY + radius).coerceAtMost(frameHeight - 1)
        val r2 = radius.toLong() * radius.toLong()

        val maxCols = if (maxX >= minX) ((maxX - minX) / step) + 1 else 0
        val maxRows = if (maxY >= minY) ((maxY - minY) / step) + 1 else 0
        val needed = maxCols * maxRows * 3
        val scratch = if (reuse != null && reuse.size >= needed) reuse else ByteArray(needed)

        var out = 0
        var y = minY
        while (y <= maxY) {
            val dy = (y - centerY).toLong()
            val dy2 = dy * dy
            if (dy2 <= r2) {
                val rowBase = y * rowStride
                var x = minX
                while (x <= maxX) {
                    val dx = (x - centerX).toLong()
                    if (dx * dx + dy2 <= r2) {
                        val idx = rowBase + x * pixelStride
                        if (idx + 2 < buffer.limit()) {
                            scratch[out++] = buffer.get(idx)
                            scratch[out++] = buffer.get(idx + 1)
                            scratch[out++] = buffer.get(idx + 2)
                        }
                    }
                    x += step
                }
            }
            y += step
        }

        return if (out == scratch.size) scratch else scratch.copyOf(out)
    }

    /**
     * Compares two extracted circular RGB arrays.
     * If [shapeMask] is provided (matching sampled pixel count), ONLY compares pixels where mask[k] == true!
     */
    fun compareRgbArrays(
        reference: ByteArray,
        current: ByteArray,
        pixelTolerance: Int,
        shapeMask: BooleanArray? = null
    ): ChangeResult {
        val len = minOf(reference.size, current.size)
        val totalPixels = len / 3
        if (totalPixels == 0) return ChangeResult(0.0, 0.0, 0, 0)

        val useMask = shapeMask != null && shapeMask.size == totalPixels
        var sampled = 0
        var changed = 0
        var deltaSum = 0L

        for (k in 0 until totalPixels) {
            if (useMask && !shapeMask!![k]) continue
            val i = k * 3
            val dr = abs((current[i].toInt() and 0xFF) - (reference[i].toInt() and 0xFF))
            val dg = abs((current[i + 1].toInt() and 0xFF) - (reference[i + 1].toInt() and 0xFF))
            val db = abs((current[i + 2].toInt() and 0xFF) - (reference[i + 2].toInt() and 0xFF))
            val maxDiff = max(dr, max(dg, db))
            sampled++
            deltaSum += maxDiff
            if (maxDiff >= pixelTolerance) changed++
        }

        if (sampled == 0) return ChangeResult(0.0, 0.0, 0, 0)
        return ChangeResult(changed * 100.0 / sampled, deltaSum.toDouble() / sampled, sampled, changed)
    }

    /**
     * Generalized HSV / neutral-luminance Color Shade Match.
     * Works for ANY target shade: deep blues, reds, greens, golds, purples, whites, grays, blacks!
     * If [shapeMask] is provided, measures % strictly inside the detected shape pixels.
     */
    fun measureColorMatch(
        currentRgb: ByteArray,
        targetR: Int,
        targetG: Int,
        targetB: Int,
        shadeTolerance: Int,
        shapeMask: BooleanArray? = null
    ): ChangeResult {
        val totalPixels = currentRgb.size / 3
        if (totalPixels == 0) return ChangeResult(0.0, 0.0, 0, 0)

        val useMask = shapeMask != null && shapeMask.size == totalPixels
        val targetHsv = FloatArray(3)
        rgbToHsv(targetR, targetG, targetB, targetHsv)
        val isNeutralTarget = targetHsv[1] < 0.22f // white / gray / black

        // Map shadeTolerance (10..120) to intuitive HSV windows
        val tNorm = (shadeTolerance.coerceIn(10, 120) / 100f)
        val hueWindowDeg = 14f + tNorm * 38f        // ~18°..60° hue slice
        val minChromaticSat = (0.58f - tNorm * 0.30f).coerceAtLeast(0.18f)
        val valWindow = 0.22f + tNorm * 0.32f       // handles glow/dimming cleanly

        val pxHsv = FloatArray(3)
        var sampled = 0
        var matched = 0
        var scoreSum = 0L

        for (k in 0 until totalPixels) {
            if (useMask && !shapeMask!![k]) continue
            val i = k * 3
            val r = currentRgb[i].toInt() and 0xFF
            val g = currentRgb[i + 1].toInt() and 0xFF
            val b = currentRgb[i + 2].toInt() and 0xFF

            rgbToHsv(r, g, b, pxHsv)
            sampled++

            val isMatch = if (isNeutralTarget) {
                val satOk = pxHsv[1] <= (0.20f + tNorm * 0.22f)
                val valDiff = abs(pxHsv[2] - targetHsv[2])
                val valOk = if (targetHsv[2] > 0.72f) {
                    pxHsv[2] >= (0.85f - tNorm * 0.25f) // bright white target
                } else if (targetHsv[2] < 0.28f) {
                    pxHsv[2] <= (0.18f + tNorm * 0.22f) // dark black target
                } else {
                    valDiff <= valWindow // mid gray target
                }
                satOk && valOk
            } else {
                val rawHueDiff = abs(pxHsv[0] - targetHsv[0])
                val hueDiff = min(rawHueDiff, 360f - rawHueDiff)
                val hueOk = hueDiff <= hueWindowDeg
                val satOk = pxHsv[1] >= minChromaticSat
                val valOk = abs(pxHsv[2] - targetHsv[2]) <= valWindow || pxHsv[2] >= (targetHsv[2] - valWindow)
                hueOk && satOk && valOk && pxHsv[2] >= (targetHsv[2] * 0.42f).coerceAtLeast(0.18f)
            }

            if (isMatch) {
                matched++
                scoreSum += 100L
            }
        }

        if (sampled == 0) return ChangeResult(0.0, 0.0, 0, 0)
        return ChangeResult(matched * 100.0 / sampled, scoreSum.toDouble() / sampled, sampled, matched)
    }

    /**
     * Automatically segments the dominant foreground shape (e.g., path, icon, arrow, badge)
     * inside the circle by finding pixels that strongly stand out from the circle's median background color.
     */
    fun detectShapeMask(
        sample: SampledCircle,
        sensitivity: Int // 10..100 (higher = catches subtler shape pixels)
    ): ShapeMaskResult {
        val n = sample.count
        if (n == 0) {
            return ShapeMaskResult(BooleanArray(0), 0, 0.0, FloatArray(0), intArrayOf(255, 255, 255))
        }

        // 1. Estimate dominant background color via coarse RGB histogram mode (immune to 10-35% foreground!)
        val bgRgb = estimateBackgroundModeRgb(sample.rgb, n)

        // 2. Compute contrast score (max RGB delta + weighted saturation lift) from background
        val scores = IntArray(n)
        var maxScore = 0
        for (k in 0 until n) {
            val i = k * 3
            val r = sample.rgb[i].toInt() and 0xFF
            val g = sample.rgb[i + 1].toInt() and 0xFF
            val b = sample.rgb[i + 2].toInt() and 0xFF
            val dr = abs(r - bgRgb[0])
            val dg = abs(g - bgRgb[1])
            val db = abs(b - bgRgb[2])
            val dist = max(dr, max(dg, db))
            scores[k] = dist
            if (dist > maxScore) maxScore = dist
        }

        // 3. Adaptive threshold from user sensitivity (10..100) scaled against observed contrast
        val sNorm = sensitivity.coerceIn(10, 100) / 100.0
        // High sensitivity -> lower threshold (~45), low sensitivity -> stricter threshold (~135)
        val userThresh = (145.0 - sNorm * 100.0).toInt().coerceIn(32, 160)
        val adaptiveFloor = (maxScore * 0.42).toInt().coerceAtLeast(32)
        val threshold = ((userThresh * 0.65) + (adaptiveFloor * 0.35)).toInt().coerceIn(32, 165)

        val mask = BooleanArray(n)
        var maskCount = 0
        var sumR = 0L; var sumG = 0L; var sumB = 0L

        for (k in 0 until n) {
            if (scores[k] >= threshold) {
                mask[k] = true
                maskCount++
                val i = k * 3
                sumR += sample.rgb[i].toInt() and 0xFF
                sumG += sample.rgb[i + 1].toInt() and 0xFF
                sumB += sample.rgb[i + 2].toInt() and 0xFF
            }
        }

        val coverage = maskCount * 100.0 / n
        val avgRgb = if (maskCount > 0) {
            intArrayOf((sumR / maskCount).toInt(), (sumG / maskCount).toInt(), (sumB / maskCount).toInt())
        } else bgRgb

        // Subsample preview points to <= 900 dots so Canvas draws the shape silhouette at 60 FPS!
        val stride = (maskCount / 900).coerceAtLeast(1)
        val previewList = FloatArray(((maskCount + stride - 1) / stride) * 2)
        var pOut = 0
        var seen = 0
        for (k in 0 until n) {
            if (!mask[k]) continue
            if (seen % stride == 0 && pOut + 1 < previewList.size) {
                previewList[pOut++] = sample.normCoords[k * 2]
                previewList[pOut++] = sample.normCoords[k * 2 + 1]
            }
            seen++
        }
        val finalPreview = if (pOut == previewList.size) previewList else previewList.copyOf(pOut)

        return ShapeMaskResult(mask, maskCount, coverage, finalPreview, avgRgb)
    }

    /**
     * Quantized 4-bit-per-channel RGB histogram mode reliably captures the dominant background
     * even when a bright icon or scrolling map edge is inside the circle.
     */
    private fun estimateBackgroundModeRgb(rgb: ByteArray, count: Int): IntArray {
        val bins = IntArray(4096) // 16 x 16 x 16
        var bestBin = 0
        var bestHits = -1
        for (k in 0 until count) {
            val i = k * 3
            val r = (rgb[i].toInt() and 0xFF) shr 4
            val g = (rgb[i + 1].toInt() and 0xFF) shr 4
            val b = (rgb[i + 2].toInt() and 0xFF) shr 4
            val idx = (r shl 8) or (g shl 4) or b
            val hits = ++bins[idx]
            if (hits > bestHits) {
                bestHits = hits
                bestBin = idx
            }
        }
        val br = ((bestBin shr 8) and 0xF) * 16 + 8
        val bg = ((bestBin shr 4) and 0xF) * 16 + 8
        val bb = (bestBin and 0xF) * 16 + 8
        return intArrayOf(br, bg, bb)
    }

    /** Fast dependency-free RGB (0..255) -> HSV (H: 0..360, S: 0..1, V: 0..1). */
    fun rgbToHsv(r: Int, g: Int, b: Int, out: FloatArray) {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val cMax = max(rf, max(gf, bf))
        val cMin = min(rf, min(gf, bf))
        val delta = cMax - cMin

        val h = when {
            delta == 0f -> 0f
            cMax == rf -> 60f * (((gf - bf) / delta) % 6f)
            cMax == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        val s = if (cMax == 0f) 0f else delta / cMax
        out[0] = h
        out[1] = s
        out[2] = cMax
    }
}
