package com.overlaycontrol.app.engine

import android.graphics.Bitmap
import android.graphics.Color
import com.overlaycontrol.app.model.VisualMatchMode
import com.overlaycontrol.app.model.VisualRule
import com.overlaycontrol.app.model.VisualSearchScope
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class VisualMatchResult(
    val found: Boolean,
    val score: Float,
    val matchedX: Int,
    val matchedY: Int,
    val matchedW: Int,
    val matchedH: Int,
    val matchedScale: Float = 1f,
    val rejectedByNegative: Boolean = false,
    val bestPositiveScore: Float = 0f,
    val bestNegativeScore: Float = 0f
)

/**
 * Pure Kotlin on-device visual learner & multi-feature template matcher.
 *
 * Combines:
 *  - Blurred Sobel edge-magnitude NCC (highly resilient to color/theme/lighting/state changes)
 *  - Zero-mean grayscale NCC (invariant to uniform brightness & contrast shifts)
 *  - Compact 36-bin HSV color histogram cosine similarity (distinguishes green vs red buttons)
 *  - Multi-example stability weighting (when 2+ positive examples exist, pixels that stay
 *    consistent across app states are up-weighted while fluctuating background/badges drop down)
 *  - Per-candidate hard-negative rejection (skips known false-positive spots while still finding
 *    the real button elsewhere on screen!)
 *  - Separate X/Y pyramid scales (accurate even for ultra-wide sliders or tall narrow strips)
 */
object VisualTemplateMatcher {

    private const val HIST_BINS = 36 // 12 hues x 2 sat tiers + 12 neutral value bins
    private const val TARGET_MAX_DIM = 48
    private const val TARGET_MIN_DIM = 12
    private const val COARSE_MAX_DIM = 22
    private const val COARSE_MIN_DIM = 10

    class CompiledModel(
        val ruleId: String,
        val workW: Int,
        val workH: Int,
        val refW: Int,
        val refH: Int,
        val workScaleX: Float,
        val workScaleY: Float,
        val positives: List<Signature>,
        val negatives: List<Signature>,
        val stabilityWeights: FloatArray, // shared across positives at (workW x workH)
        val coarsePositives: List<Signature>,
        val coarseWeights: FloatArray,
        val coarseW: Int,
        val coarseH: Int,
        val coarseScaleX: Float,
        val coarseScaleY: Float
    )

    class Signature(
        val w: Int,
        val h: Int,
        val gray: FloatArray,
        val edge: FloatArray,
        val hist: FloatArray,
        val isFlatGray: Boolean,
        val isFlatEdge: Boolean
    )

    private class ImagePlane(
        val w: Int,
        val h: Int,
        val scaleX: Float,
        val scaleY: Float,
        val gray: FloatArray,
        val edge: FloatArray,
        val r: IntArray,
        val g: IntArray,
        val b: IntArray
    )

    fun compile(
        rule: VisualRule,
        positiveBitmaps: List<Bitmap>,
        negativeBitmaps: List<Bitmap>
    ): CompiledModel? {
        if (positiveBitmaps.isEmpty()) return null
        val refW = rule.regionW.coerceAtLeast(20)
        val refH = rule.regionH.coerceAtLeast(20)

        val workAspectScale = (TARGET_MAX_DIM.toFloat() / max(refW, refH)).coerceIn(0.02f, 1.0f)
        val workW = (refW * workAspectScale).toInt().coerceIn(TARGET_MIN_DIM, TARGET_MAX_DIM)
        val workH = (refH * workAspectScale).toInt().coerceIn(TARGET_MIN_DIM, TARGET_MAX_DIM)
        // Exact per-axis scale ensures ultra-wide sliders & tall strips never mismatch plane sizes!
        val workScaleX = workW.toFloat() / refW
        val workScaleY = workH.toFloat() / refH

        val positives = positiveBitmaps.map { bmp ->
            extractSignatureAreaAvg(bmp, workW, workH)
        }
        val negatives = negativeBitmaps.map { bmp ->
            extractSignatureAreaAvg(bmp, workW, workH)
        }

        val stabilityWeights = computeStabilityWeights(positives, workW, workH)

        // Coarse pyramid templates for fast whole-screen scanning
        val coarseAspectScale = (COARSE_MAX_DIM.toFloat() / max(refW, refH)).coerceIn(0.01f, workAspectScale)
        val coarseW = (refW * coarseAspectScale).toInt().coerceIn(COARSE_MIN_DIM, min(COARSE_MAX_DIM, workW))
        val coarseH = (refH * coarseAspectScale).toInt().coerceIn(COARSE_MIN_DIM, min(COARSE_MAX_DIM, workH))
        val coarseScaleX = coarseW.toFloat() / refW
        val coarseScaleY = coarseH.toFloat() / refH

        val coarsePositives = positiveBitmaps.map { bmp ->
            extractSignatureAreaAvg(bmp, coarseW, coarseH)
        }
        val coarseWeights = computeStabilityWeights(coarsePositives, coarseW, coarseH)

        return CompiledModel(
            ruleId = rule.id,
            workW = workW,
            workH = workH,
            refW = refW,
            refH = refH,
            workScaleX = workScaleX,
            workScaleY = workScaleY,
            positives = positives,
            negatives = negatives,
            stabilityWeights = stabilityWeights,
            coarsePositives = coarsePositives,
            coarseWeights = coarseWeights,
            coarseW = coarseW,
            coarseH = coarseH,
            coarseScaleX = coarseScaleX,
            coarseScaleY = coarseScaleY
        )
    }

    /**
     * Generates a visual preview showing the structural edges/salient pixels the learner focuses on.
     * Green brightness = learned importance (strong edge & stable across examples).
     */
    fun buildEdgePreviewBitmap(
        crop: Bitmap,
        positiveExamplesForStability: List<Bitmap> = emptyList()
    ): Bitmap {
        val w = crop.width.coerceIn(24, 160)
        val h = ((crop.height.toFloat() / crop.width.coerceAtLeast(1)) * w).toInt().coerceIn(24, 160)
        val scaled = Bitmap.createScaledBitmap(crop, w, h, true)
        val sig = extractSignature(scaled)
        if (scaled !== crop) scaled.recycle()

        val weights = if (positiveExamplesForStability.size >= 2) {
            val sigs = positiveExamplesForStability.map { bmp ->
                val s = Bitmap.createScaledBitmap(bmp, w, h, true)
                val ex = extractSignature(s)
                if (s !== bmp) s.recycle()
                ex
            }
            computeStabilityWeights(sigs, w, h)
        } else {
            FloatArray(w * h) { 1f }
        }

        val out = IntArray(w * h)
        for (i in 0 until w * h) {
            val strength = (sig.edge[i] * 2.2f * weights[i]).coerceIn(0f, 1f)
            if (strength > 0.14f) {
                val alpha = (strength * 215f).toInt().coerceIn(30, 220)
                val green = (160 + strength * 95f).toInt().coerceIn(160, 255)
                val blue = (80 + strength * 70f).toInt().coerceIn(80, 150)
                out[i] = Color.argb(alpha, 0, green, blue)
            } else {
                out[i] = Color.TRANSPARENT
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Matches a compiled rule against a full-resolution Bitmap (used for "Test Match" & tests). */
    fun findBestMatch(
        model: CompiledModel,
        rule: VisualRule,
        screenshot: Bitmap
    ): VisualMatchResult {
        val w = screenshot.width
        val h = screenshot.height
        val pixels = IntArray(w * h)
        screenshot.getPixels(pixels, 0, w, 0, 0, w, h)
        val reader: (Int, Int) -> Int = { sx, sy ->
            val cx = sx.coerceIn(0, w - 1)
            val cy = sy.coerceIn(0, h - 1)
            pixels[cy * w + cx]
        }
        return findBestMatchGeneric(model, rule, w, h, reader)
    }

    /** Matches a compiled rule against a live MediaProjection RGBA_8888 ByteBuffer. */
    fun findBestMatch(
        model: CompiledModel,
        rule: VisualRule,
        buffer: ByteBuffer,
        frameWidth: Int,
        frameHeight: Int,
        rowStride: Int,
        pixelStride: Int
    ): VisualMatchResult {
        val limit = buffer.limit()
        val reader: (Int, Int) -> Int = { sx, sy ->
            val cx = sx.coerceIn(0, frameWidth - 1)
            val cy = sy.coerceIn(0, frameHeight - 1)
            val idx = cy * rowStride + cx * pixelStride
            if (idx + 2 < limit) {
                val r = buffer.get(idx).toInt() and 0xFF
                val g = buffer.get(idx + 1).toInt() and 0xFF
                val b = buffer.get(idx + 2).toInt() and 0xFF
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            } else {
                Color.BLACK
            }
        }
        return findBestMatchGeneric(model, rule, frameWidth, frameHeight, reader)
    }

    private fun findBestMatchGeneric(
        model: CompiledModel,
        rule: VisualRule,
        frameW: Int,
        frameH: Int,
        pixelAt: (Int, Int) -> Int
    ): VisualMatchResult {
        val sxRatio = frameW.toFloat() / rule.refScreenW.coerceAtLeast(1)
        val syRatio = frameH.toFloat() / rule.refScreenH.coerceAtLeast(1)
        val expX = (rule.regionX * sxRatio).toInt()
        val expY = (rule.regionY * syRatio).toInt()
        val expW = (model.refW * sxRatio).toInt().coerceIn(16, frameW)
        val expH = (model.refH * syRatio).toInt().coerceIn(16, frameH)

        val candidates = mutableListOf<Pair<Int, Int>>() // screen (topLeftX, topLeftY)

        if (rule.searchScope == VisualSearchScope.FULL_SCREEN) {
            val coarsePlane = buildPlane(
                pixelAt, frameW, frameH,
                0, 0, frameW, frameH,
                model.coarseScaleX / sxRatio,
                model.coarseScaleY / syRatio
            )
            val topPeaks = findTopPeaks(
                coarsePlane,
                model.coarsePositives,
                model.coarseWeights,
                model.coarseW,
                model.coarseH,
                rule.matchMode,
                maxPeaks = 8,
                stride = 1
            )
            for (peak in topPeaks) {
                val px = (peak.x / coarsePlane.scaleX).toInt()
                val py = (peak.y / coarsePlane.scaleY).toInt()
                candidates.add(px to py)
            }
            if (candidates.isEmpty()) candidates.add(expX to expY)
        } else {
            val margin = rule.searchMarginPx.coerceIn(40, 800)
            val sx0 = (expX - margin).coerceAtLeast(0)
            val sy0 = (expY - margin).coerceAtLeast(0)
            val sx1 = (expX + expW + margin).coerceAtMost(frameW)
            val sy1 = (expY + expH + margin).coerceAtMost(frameH)

            val localPlane = buildPlane(
                pixelAt, frameW, frameH,
                sx0, sy0, (sx1 - sx0).coerceAtLeast(expW), (sy1 - sy0).coerceAtLeast(expH),
                model.workScaleX / sxRatio,
                model.workScaleY / syRatio
            )
            val peaks = findTopPeaks(
                localPlane,
                model.positives,
                model.stabilityWeights,
                model.workW,
                model.workH,
                rule.matchMode,
                maxPeaks = 4,
                stride = 2
            )
            for (peak in peaks) {
                val px = sx0 + (peak.x / localPlane.scaleX).toInt()
                val py = sy0 + (peak.y / localPlane.scaleY).toInt()
                candidates.add(px to py)
            }
            if (candidates.isEmpty() || rule.allowScaleTolerance) {
                candidates.add(expX to expY)
            }
        }

        // Fine refinement around each top candidate, checking negative rejection PER CANDIDATE
        // so a known false-positive spot elsewhere never hides the real button!
        val scales = if (rule.allowScaleTolerance) floatArrayOf(0.90f, 1.0f, 1.10f) else floatArrayOf(1.0f)

        var bestValidScore = 0f
        var bestValidNeg = 0f
        var bestValidX = expX
        var bestValidY = expY
        var bestValidW = expW
        var bestValidH = expH
        var bestValidScale = 1f

        var bestAnyScore = 0f
        var bestAnyNeg = 0f
        var bestAnyX = expX
        var bestAnyY = expY
        var bestAnyW = expW
        var bestAnyH = expH
        var bestAnyScale = 1f
        var anyRejected = false

        val padScreen = (max(expW, expH) * 0.22f).toInt().coerceIn(20, 64)
        // Track spatial zones suppressed by negative examples so the matcher cannot dodge
        // a known "Not This" button by sliding a few pixels off-center!
        val rejectedZones = mutableListOf<IntArray>() // [centerX, centerY, halfW, halfH]
        // Track top unrefined candidate per scale so sub-cell phase refinement snaps EVERY scale
        // onto exact button borders (prevents a 2-3px offset from disqualifying a 1.1x/0.9x match!).
        val bestPerScale = mutableListOf<Triple<Int, Int, Float>>()

        for (sc in scales) {
            val curW = (expW * sc).toInt().coerceIn(16, frameW)
            val curH = (expH * sc).toInt().coerceIn(16, frameH)
            val curScaleX = model.workW.toFloat() / curW
            val curScaleY = model.workH.toFloat() / curH
            var scaleBestScore = 0f
            var scaleBestX = expX
            var scaleBestY = expY

            for ((cx, cy) in candidates) {
                val rx0 = (cx - padScreen).coerceAtLeast(0)
                val ry0 = (cy - padScreen).coerceAtLeast(0)
                val rx1 = (cx + curW + padScreen).coerceAtMost(frameW)
                val ry1 = (cy + curH + padScreen).coerceAtMost(frameH)
                if (rx1 - rx0 < curW || ry1 - ry0 < curH) continue

                val finePlane = buildPlane(
                    pixelAt, frameW, frameH,
                    rx0, ry0, rx1 - rx0, ry1 - ry0,
                    curScaleX, curScaleY
                )
                val maxX = finePlane.w - model.workW
                val maxY = finePlane.h - model.workH
                if (maxX < 0 || maxY < 0) continue

                // Pass 1: find local negative rejections first & record their suppression zones
                if (model.negatives.isNotEmpty()) {
                    for (py in 0..maxY) {
                        for (px in 0..maxX) {
                            val pScore = scoreWindowBest(
                                finePlane, px, py,
                                model.positives,
                                model.stabilityWeights,
                                model.workW, model.workH,
                                rule.matchMode
                            )
                            if (pScore < rule.confidenceThreshold * 0.85f) continue
                            val negScore = scoreWindowBest(
                                finePlane, px, py,
                                model.negatives,
                                null,
                                model.workW, model.workH,
                                rule.matchMode
                            )
                            if (negScore >= (rule.confidenceThreshold * 0.85f) && negScore >= pScore) {
                                val mx = rx0 + (px / finePlane.scaleX).toInt()
                                val my = ry0 + (py / finePlane.scaleY).toInt()
                                rejectedZones.add(intArrayOf(mx + curW / 2, my + curH / 2, (curW * 0.45f).toInt(), (curH * 0.45f).toInt()))
                            }
                        }
                    }
                }

                // Pass 2: select best valid (non-suppressed) match + best overall match for telemetry
                for (py in 0..maxY) {
                    for (px in 0..maxX) {
                        val pScore = scoreWindowBest(
                            finePlane, px, py,
                            model.positives,
                            model.stabilityWeights,
                            model.workW, model.workH,
                            rule.matchMode
                        )
                        val mx = rx0 + (px / finePlane.scaleX).toInt()
                        val my = ry0 + (py / finePlane.scaleY).toInt()
                        if (pScore > scaleBestScore) {
                            scaleBestScore = pScore
                            scaleBestX = mx
                            scaleBestY = my
                        }
                        if (pScore <= bestAnyScore && pScore <= bestValidScore) continue

                        val mcx = mx + curW / 2
                        val mcy = my + curH / 2
                        val suppressedByNeg = rejectedZones.any { z ->
                            abs(mcx - z[0]) <= z[2] && abs(mcy - z[1]) <= z[3]
                        }

                        val negScore = if (model.negatives.isNotEmpty() && pScore >= rule.confidenceThreshold * 0.85f) {
                            scoreWindowBest(
                                finePlane, px, py,
                                model.negatives,
                                null,
                                model.workW, model.workH,
                                rule.matchMode
                            )
                        } else 0f

                        val isNegRejected = suppressedByNeg || (
                            model.negatives.isNotEmpty() &&
                                negScore >= (rule.confidenceThreshold * 0.85f) &&
                                negScore >= pScore
                            )

                        if (pScore > bestAnyScore) {
                            bestAnyScore = pScore
                            bestAnyNeg = negScore
                            bestAnyX = mx
                            bestAnyY = my
                            bestAnyW = curW
                            bestAnyH = curH
                            bestAnyScale = sc
                            anyRejected = isNegRejected
                        }

                        if (!isNegRejected && pScore > bestValidScore) {
                            bestValidScore = pScore
                            bestValidNeg = negScore
                            bestValidX = mx
                            bestValidY = my
                            bestValidW = curW
                            bestValidH = curH
                            bestValidScale = sc
                        }
                    }
                }
            }
            if (scaleBestScore > 0f) {
                bestPerScale.add(Triple(scaleBestX, scaleBestY, sc))
            }
        }

        // Sub-cell phase refinement around best candidate of EACH scale (plus bestValid if distinct)
        // so crisp thin borders/text align cleanly even when shifted by half a downsampled cell!
        val refineTargets = bestPerScale.toMutableList()
        if (bestValidScore > 0f && refineTargets.none { it.first == bestValidX && it.second == bestValidY && it.third == bestValidScale }) {
            refineTargets.add(Triple(bestValidX, bestValidY, bestValidScale))
        }
        for ((tx, ty, sc) in refineTargets) {
            val curW = (expW * sc).toInt().coerceIn(16, frameW)
            val curH = (expH * sc).toInt().coerceIn(16, frameH)
            val stepX = max(1, curW / model.workW)
            val stepY = max(1, curH / model.workH)
            val dxOffsets = intArrayOf(-stepX / 2, 0, stepX / 2)
            val dyOffsets = intArrayOf(-stepY / 2, 0, stepY / 2)
            for (dy in dyOffsets) {
                for (dx in dxOffsets) {
                    if (dx == 0 && dy == 0) continue
                    val sx = (tx + dx).coerceIn(0, max(0, frameW - curW))
                    val sy = (ty + dy).coerceIn(0, max(0, frameH - curH))
                    val patch = buildPlane(
                        pixelAt, frameW, frameH,
                        sx, sy, curW, curH,
                        model.workW.toFloat() / curW,
                        model.workH.toFloat() / curH
                    )
                    if (patch.w != model.workW || patch.h != model.workH) continue
                    val pScore = scoreWindowBest(
                        patch, 0, 0,
                        model.positives,
                        model.stabilityWeights,
                        model.workW, model.workH,
                        rule.matchMode
                    )
                    if (pScore <= bestAnyScore && pScore <= bestValidScore) continue
                    val negScore = if (model.negatives.isNotEmpty() && pScore >= rule.confidenceThreshold * 0.85f) {
                        scoreWindowBest(
                            patch, 0, 0,
                            model.negatives,
                            null,
                            model.workW, model.workH,
                            rule.matchMode
                        )
                    } else 0f
                    val suppressedByNeg = rejectedZones.any { z ->
                        abs((sx + curW / 2) - z[0]) <= z[2] && abs((sy + curH / 2) - z[1]) <= z[3]
                    }
                    val isNegRejected = suppressedByNeg || (
                        model.negatives.isNotEmpty() &&
                            negScore >= (rule.confidenceThreshold * 0.85f) &&
                            negScore >= pScore
                        )
                    if (pScore > bestAnyScore) {
                        bestAnyScore = pScore
                        bestAnyNeg = negScore
                        bestAnyX = sx
                        bestAnyY = sy
                        bestAnyW = curW
                        bestAnyH = curH
                        bestAnyScale = sc
                        anyRejected = isNegRejected
                    }
                    if (!isNegRejected && pScore > bestValidScore) {
                        bestValidScore = pScore
                        bestValidNeg = negScore
                        bestValidX = sx
                        bestValidY = sy
                        bestValidW = curW
                        bestValidH = curH
                        bestValidScale = sc
                    }
                }
            }
        }

        val foundValid = bestValidScore >= rule.confidenceThreshold
        return if (foundValid) {
            VisualMatchResult(
                found = true,
                score = bestValidScore,
                matchedX = bestValidX.coerceIn(0, max(0, frameW - bestValidW)),
                matchedY = bestValidY.coerceIn(0, max(0, frameH - bestValidH)),
                matchedW = bestValidW,
                matchedH = bestValidH,
                matchedScale = bestValidScale,
                rejectedByNegative = false,
                bestPositiveScore = bestValidScore,
                bestNegativeScore = bestValidNeg
            )
        } else {
            VisualMatchResult(
                found = false,
                score = bestAnyScore,
                matchedX = bestAnyX.coerceIn(0, max(0, frameW - bestAnyW)),
                matchedY = bestAnyY.coerceIn(0, max(0, frameH - bestAnyH)),
                matchedW = bestAnyW,
                matchedH = bestAnyH,
                matchedScale = bestAnyScale,
                rejectedByNegative = anyRejected,
                bestPositiveScore = bestAnyScore,
                bestNegativeScore = bestAnyNeg
            )
        }
    }

    private data class Peak(val x: Int, val y: Int, val score: Float)

    private fun findTopPeaks(
        plane: ImagePlane,
        protos: List<Signature>,
        weights: FloatArray,
        tw: Int,
        th: Int,
        mode: VisualMatchMode,
        maxPeaks: Int,
        stride: Int
    ): List<Peak> {
        val maxX = plane.w - tw
        val maxY = plane.h - th
        if (maxX < 0 || maxY < 0) return emptyList()

        val minDistSq = max(9, (min(tw, th) * 0.55f).toInt()).let { it * it }
        val peaks = mutableListOf<Peak>()

        var y = 0
        while (y <= maxY) {
            var x = 0
            while (x <= maxX) {
                val sc = scoreWindowBest(plane, x, y, protos, weights, tw, th, mode)
                if (sc > 0.25f) {
                    var replaced = false
                    var tooClose = false
                    for (i in peaks.indices) {
                        val dx = peaks[i].x - x
                        val dy = peaks[i].y - y
                        if (dx * dx + dy * dy < minDistSq) {
                            tooClose = true
                            if (sc > peaks[i].score) {
                                peaks[i] = Peak(x, y, sc)
                                replaced = true
                            }
                            break
                        }
                    }
                    if (!tooClose) {
                        peaks.add(Peak(x, y, sc))
                        if (peaks.size > maxPeaks * 2) {
                            peaks.sortByDescending { it.score }
                            while (peaks.size > maxPeaks) peaks.removeAt(peaks.lastIndex)
                        }
                    } else if (replaced) {
                        peaks.sortByDescending { it.score }
                    }
                }
                x += stride
            }
            y += stride
        }
        peaks.sortByDescending { it.score }
        return peaks.take(maxPeaks)
    }

    private fun scoreWindowBest(
        plane: ImagePlane,
        startX: Int,
        startY: Int,
        protos: List<Signature>,
        weights: FloatArray?,
        tw: Int,
        th: Int,
        mode: VisualMatchMode
    ): Float {
        val hist = if (mode == VisualMatchMode.SHAPE_ONLY) null else computeWindowHist(plane, startX, startY, tw, th)
        var best = 0f
        for (proto in protos) {
            val edgeNcc = windowWeightedNcc(plane.edge, plane.w, startX, startY, proto.edge, weights, tw, th, proto.isFlatEdge)
            val grayNcc = windowWeightedNcc(plane.gray, plane.w, startX, startY, proto.gray, weights, tw, th, proto.isFlatGray)
            val colorSim = if (hist != null) cosineSim(hist, proto.hist) else 0f

            val score = when (mode) {
                VisualMatchMode.SHAPE_ONLY -> 0.84f * edgeNcc + 0.16f * grayNcc
                VisualMatchMode.SHAPE_AND_COLOR -> 0.50f * edgeNcc + 0.25f * grayNcc + 0.25f * colorSim
                VisualMatchMode.STRICT -> 0.35f * edgeNcc + 0.45f * grayNcc + 0.20f * colorSim
            }
            if (score > best) best = score
        }
        return best.coerceIn(0f, 1f)
    }

    private fun buildPlane(
        pixelAt: (Int, Int) -> Int,
        frameW: Int,
        frameH: Int,
        srcX: Int,
        srcY: Int,
        srcW: Int,
        srcH: Int,
        scaleX: Float,
        scaleY: Float
    ): ImagePlane {
        val pw = Math.round(srcW * scaleX).coerceAtLeast(8)
        val ph = Math.round(srcH * scaleY).coerceAtLeast(8)
        val n = pw * ph
        val gray = FloatArray(n)
        val rArr = IntArray(n)
        val gArr = IntArray(n)
        val bArr = IntArray(n)

        val invScaleX = srcW.toFloat() / pw
        val invScaleY = srcH.toFloat() / ph
        // Area-average sampling (up to 4x4 stratified grid per output cell) so thin text
        // and button outlines are NEVER skipped during downsampling!
        val sxSamples = invScaleX.toInt().coerceIn(1, 4)
        val sySamples = invScaleY.toInt().coerceIn(1, 4)
        val totalSamples = sxSamples * sySamples

        for (y in 0 until ph) {
            val cellY0 = srcY + y * invScaleY
            val rowOff = y * pw
            for (x in 0 until pw) {
                val cellX0 = srcX + x * invScaleX
                var rSum = 0
                var gSum = 0
                var bSum = 0
                for (jy in 0 until sySamples) {
                    val sy = (cellY0 + ((jy + 0.5f) / sySamples) * invScaleY).toInt().coerceIn(0, frameH - 1)
                    for (jx in 0 until sxSamples) {
                        val sx = (cellX0 + ((jx + 0.5f) / sxSamples) * invScaleX).toInt().coerceIn(0, frameW - 1)
                        val px = pixelAt(sx, sy)
                        rSum += (px shr 16) and 0xFF
                        gSum += (px shr 8) and 0xFF
                        bSum += px and 0xFF
                    }
                }
                val r = rSum / totalSamples
                val g = gSum / totalSamples
                val b = bSum / totalSamples
                val idx = rowOff + x
                rArr[idx] = r
                gArr[idx] = g
                bArr[idx] = b
                gray[idx] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            }
        }
        val edge = computeBlurredSobel(gray, pw, ph)
        return ImagePlane(
            pw, ph,
            pw.toFloat() / srcW.coerceAtLeast(1),
            ph.toFloat() / srcH.coerceAtLeast(1),
            gray, edge, rArr, gArr, bArr
        )
    }

    /**
     * Extracts a template Signature using the exact same area-averaging pipeline as live frames
     * so templates match themselves near ~0.99-1.00 and align cleanly on thin borders & text!
     */
    private fun extractSignatureAreaAvg(bmp: Bitmap, targetW: Int, targetH: Int): Signature {
        val bw = bmp.width
        val bh = bmp.height
        val pixels = IntArray(bw * bh)
        bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)
        val plane = buildPlane(
            pixelAt = { x, y -> pixels[y * bw + x] },
            frameW = bw,
            frameH = bh,
            srcX = 0,
            srcY = 0,
            srcW = bw,
            srcH = bh,
            scaleX = targetW.toFloat() / bw.coerceAtLeast(1),
            scaleY = targetH.toFloat() / bh.coerceAtLeast(1)
        )
        val hist = FloatArray(HIST_BINS)
        for (i in 0 until plane.w * plane.h) {
            hist[rgbToHistBin(plane.r[i], plane.g[i], plane.b[i])] += 1f
        }
        normalizeL2(hist)
        return Signature(
            w = plane.w,
            h = plane.h,
            gray = plane.gray,
            edge = plane.edge,
            hist = hist,
            isFlatGray = isNearlyFlat(plane.gray),
            isFlatEdge = isNearlyFlat(plane.edge)
        )
    }

    private fun extractSignature(bmp: Bitmap): Signature {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        val gray = FloatArray(w * h)
        val hist = FloatArray(HIST_BINS)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            gray[i] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            hist[rgbToHistBin(r, g, b)] += 1f
        }
        normalizeL2(hist)
        val edge = computeBlurredSobel(gray, w, h)
        return Signature(
            w = w,
            h = h,
            gray = gray,
            edge = edge,
            hist = hist,
            isFlatGray = isNearlyFlat(gray),
            isFlatEdge = isNearlyFlat(edge)
        )
    }

    /**
     * Learns which parts of the boxed button stay consistent across multiple positive state examples!
     * With 1 example: applies a gentle center focus (reduces noise from loose edges around a button).
     * With 2+ examples: computes per-pixel standard deviation across examples and down-weights
     * fluctuating regions (badges, highlights, changing backgrounds) automatically.
     */
    private fun computeStabilityWeights(positives: List<Signature>, w: Int, h: Int): FloatArray {
        val n = w * h
        val weights = FloatArray(n)
        val cx = (w - 1) * 0.5f
        val cy = (h - 1) * 0.5f
        val maxDist = sqrt(cx * cx + cy * cy).coerceAtLeast(1f)

        if (positives.size < 2) {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val d = sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy)) / maxDist
                    weights[y * w + x] = (1.0f - d * 0.28f).coerceIn(0.72f, 1.0f)
                }
            }
            return weights
        }

        val count = positives.size.toFloat()
        for (i in 0 until n) {
            var sumG = 0f; var sumE = 0f
            for (p in positives) {
                sumG += p.gray[i]
                sumE += p.edge[i]
            }
            val meanG = sumG / count
            val meanE = sumE / count
            var varG = 0f; var varE = 0f
            for (p in positives) {
                val dg = p.gray[i] - meanG
                val de = p.edge[i] - meanE
                varG += dg * dg
                varE += de * de
            }
            val std = sqrt((varG + varE) / (2f * count))
            weights[i] = (1.0f - std * 3.2f).coerceIn(0.15f, 1.0f)
        }
        return weights
    }

    /** Computes Sobel gradient magnitude + gentle 3×3 blur for tolerance to 1–2px shifts. */
    private fun computeBlurredSobel(gray: FloatArray, w: Int, h: Int): FloatArray {
        val raw = FloatArray(w * h)
        var maxMag = 0.001f
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val tl = gray[row - w + x - 1]
                val tc = gray[row - w + x]
                val tr = gray[row - w + x + 1]
                val ml = gray[row + x - 1]
                val mr = gray[row + x + 1]
                val bl = gray[row + w + x - 1]
                val bc = gray[row + w + x]
                val br = gray[row + w + x + 1]

                val gx = -tl + tr - 2f * ml + 2f * mr - bl + br
                val gy = -tl - 2f * tc - tr + bl + 2f * bc + br
                val mag = sqrt(gx * gx + gy * gy)
                raw[row + x] = mag
                if (mag > maxMag) maxMag = mag
            }
        }
        val norm = 1f / max(maxMag, 0.25f)
        val out = FloatArray(w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val sum =
                    raw[row + x] * 4f +
                        raw[row - w + x] + raw[row + w + x] + raw[row + x - 1] + raw[row + x + 1]
                out[row + x] = (sum * 0.125f * norm).coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun windowWeightedNcc(
        src: FloatArray,
        srcW: Int,
        startX: Int,
        startY: Int,
        tpl: FloatArray,
        weights: FloatArray?,
        tw: Int,
        th: Int,
        tplIsFlat: Boolean
    ): Float {
        var wSum = 0f
        var sumS = 0f
        var sumT = 0f
        var k = 0
        for (y in 0 until th) {
            val rowOff = (startY + y) * srcW + startX
            for (x in 0 until tw) {
                val w = weights?.get(k) ?: 1f
                wSum += w
                sumS += src[rowOff + x] * w
                sumT += tpl[k] * w
                k++
            }
        }
        if (wSum <= 0.0001f) return 0f
        val meanS = sumS / wSum
        val meanT = sumT / wSum

        var num = 0f
        var denS = 0f
        var denT = 0f
        k = 0
        for (y in 0 until th) {
            val rowOff = (startY + y) * srcW + startX
            for (x in 0 until tw) {
                val w = weights?.get(k) ?: 1f
                val ds = src[rowOff + x] - meanS
                val dt = tpl[k] - meanT
                num += w * ds * dt
                denS += w * ds * ds
                denT += w * dt * dt
                k++
            }
        }

        if (tplIsFlat) {
            return if (denS / wSum < 0.003f) {
                (1f - abs(meanS - meanT) * 2.5f).coerceIn(0f, 1f)
            } else 0f
        }
        val denom = sqrt(denS * denT)
        if (denom < 0.0005f) return 0f
        return (num / denom).coerceIn(0f, 1f)
    }

    private fun computeWindowHist(
        plane: ImagePlane,
        startX: Int,
        startY: Int,
        tw: Int,
        th: Int
    ): FloatArray {
        val hist = FloatArray(HIST_BINS)
        for (y in 0 until th) {
            val rowOff = (startY + y) * plane.w + startX
            for (x in 0 until tw) {
                val idx = rowOff + x
                hist[rgbToHistBin(plane.r[idx], plane.g[idx], plane.b[idx])] += 1f
            }
        }
        normalizeL2(hist)
        return hist
    }

    private fun rgbToHistBin(r: Int, g: Int, b: Int): Int {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val cMax = max(rf, max(gf, bf))
        val cMin = min(rf, min(gf, bf))
        val delta = cMax - cMin
        val sat = if (cMax == 0f) 0f else delta / cMax

        if (sat < 0.22f) {
            val vBin = (cMax * 11.99f).toInt().coerceIn(0, 11)
            return 24 + vBin
        }
        var h = when {
            delta == 0f -> 0f
            cMax == rf -> 60f * (((gf - bf) / delta) % 6f)
            cMax == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }
        if (h < 0f) h += 360f
        val hBin = (h / 30f).toInt().coerceIn(0, 11)
        val sTier = if (sat >= 0.58f) 1 else 0
        return hBin * 2 + sTier
    }

    private fun normalizeL2(v: FloatArray) {
        var sumSq = 0f
        for (x in v) sumSq += x * x
        if (sumSq <= 1e-8f) return
        val inv = 1f / sqrt(sumSq)
        for (i in v.indices) v[i] *= inv
    }

    private fun cosineSim(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot.coerceIn(0f, 1f)
    }

    private fun isNearlyFlat(arr: FloatArray): Boolean {
        if (arr.isEmpty()) return true
        var sum = 0f
        for (v in arr) sum += v
        val mean = sum / arr.size
        var varSum = 0f
        for (v in arr) {
            val d = v - mean
            varSum += d * d
        }
        return (varSum / arr.size) < 0.0018f
    }
}
