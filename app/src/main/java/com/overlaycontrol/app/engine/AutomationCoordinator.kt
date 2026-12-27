package com.overlaycontrol.app.engine

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.overlaycontrol.app.data.ProfileStore
import com.overlaycontrol.app.data.VisualRuleStore
import com.overlaycontrol.app.model.DetectionMode
import com.overlaycontrol.app.model.LinkedClicker
import com.overlaycontrol.app.model.NodeKind
import com.overlaycontrol.app.model.OverlayNode
import com.overlaycontrol.app.model.VisualActionType
import com.overlaycontrol.app.model.VisualRule
import com.overlaycontrol.app.service.AutoClickAccessibilityService
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Coordinates:
 *  - Standalone timer Clickers (autoRepeatOnTimer == true)
 *  - Pixel Watchers (circular graphic change detection) triggering their linked Clickers in order
 */
class AutomationCoordinator(
    private val context: Context,
    private val onStateChanged: (running: Boolean) -> Unit,
    private val onVisualUpdate: () -> Unit,
    private val onStatusMessage: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoClickRunnables = ConcurrentHashMap<String, Runnable>()
    private val pendingTapRunnables = mutableListOf<Runnable>()
    private val watchStates = ConcurrentHashMap<String, WatchState>()
    private val visualStates = ConcurrentHashMap<String, VisualRuleState>()
    private val compiledModels = ConcurrentHashMap<String, VisualTemplateMatcher.CompiledModel>()
    private var visualThread: HandlerThread? = null
    private var visualHandler: Handler? = null
    private var visualPollRunnable: Runnable? = null

    @Volatile
    private var lastMatchedCrop: Bitmap? = null
    @Volatile
    var lastMatchedRuleId: String? = null
        private set

    private val captureEngine = ScreenCaptureEngine(
        context = context,
        onFrame = ::handleCaptureFrame,
        onStopped = {
            mainHandler.post {
                if (isRunning && hasAnyCaptureRequirement()) {
                    onStatusMessage("Screen capture ended by Android.")
                }
            }
        }
    )

    @Volatile
    var isRunning: Boolean = false
        private set

    // Wait briefly after MediaProjection starts so closing the dimmed consent dialog
    // isn't captured as the initial baseline snapshot.
    @Volatile
    private var baselineReadyAtMs: Long = 0L

    private var watchPollRunnable: Runnable? = null

    private data class WatchState(
        var referenceRgb: ByteArray? = null,
        var shapeMask: BooleanArray? = null,
        var normCoords: FloatArray? = null,
        var refX: Int = 0,
        var refY: Int = 0,
        var refRadius: Int = 0,
        var refStep: Int = 1,
        var consecutiveHits: Int = 0,
        var lastTriggerMs: Long = 0L,
        var lastSampleMs: Long = 0L
    )

    private data class VisualRuleState(
        var consecutiveHits: Int = 0,
        var lastTriggerMs: Long = 0L,
        var lastPollMs: Long = 0L
    )

    fun hasEnabledWatchZones(): Boolean =
        ProfileStore.get(context).watchers.any { it.enabled }

    fun hasEnabledVisualRules(): Boolean =
        VisualRuleStore.hasEnabledRules(context)

    fun hasAnyCaptureRequirement(): Boolean =
        hasEnabledWatchZones() || hasEnabledVisualRules()

    fun hasActiveCapture(): Boolean = captureEngine.isActive

    fun invalidateVisualRuleCache(ruleId: String? = null) {
        if (ruleId != null) {
            compiledModels.remove(ruleId)
            visualStates.remove(ruleId)
        } else {
            compiledModels.clear()
            visualStates.clear()
        }
    }

    fun start(projectionResultCode: Int? = null, projectionData: Intent? = null): Boolean {
        val accessibility = AutoClickAccessibilityService.instance
        if (accessibility == null) {
            onStatusMessage("Enable Tap Automation Service first.")
            return false
        }

        val profile = ProfileStore.get(context)
        val activeWatchers = profile.watchers.filter { it.enabled }
        val activeTimerClickers = profile.clickers.filter { it.enabled && it.autoRepeatOnTimer }
        val activeVisualRules = VisualRuleStore.getAll(context).filter { it.enabled && it.positiveExamples.isNotEmpty() }

        if (activeWatchers.isEmpty() && activeTimerClickers.isEmpty() && activeVisualRules.isEmpty()) {
            onStatusMessage("Enable a Visual Action, Watcher, or Timer Clicker first.")
            return false
        }

        val needsCapture = activeWatchers.isNotEmpty() || activeVisualRules.isNotEmpty()
        if (needsCapture && !captureEngine.isActive) {
            if (projectionResultCode == null || projectionData == null) {
                onStatusMessage("Screen capture permission required.")
                return false
            }
            val started = captureEngine.start(projectionResultCode, projectionData)
            if (!started) {
                onStatusMessage("Failed to start screen capture.")
                return false
            }
        }
        Log.i(
            "OverlayControl",
            "Automation started: visualRules=${activeVisualRules.size} watchers=${activeWatchers.size} timers=${activeTimerClickers.size}"
        )

        stopLoopsOnly()
        isRunning = true
        baselineReadyAtMs = System.currentTimeMillis() + 550L
        onStateChanged(true)

        val metrics = ScreenUtils.getRealScreenMetrics(context)
        for (clicker in activeTimerClickers) {
            clicker.statusText = "Timer"
            scheduleAutoClick(clicker, initialDelayMs = 80L, metrics.widthPx, metrics.heightPx)
        }
        for (watcher in activeWatchers) {
            watcher.statusText = "Watching"
            val st = watchStates.getOrPut(watcher.id) { WatchState() }
            st.consecutiveHits = 0
        }
        for (rule in activeVisualRules) {
            rule.statusText = "Scanning"
            rule.liveRejectedByNeg = false
            visualStates.getOrPut(rule.id) { VisualRuleState() }.consecutiveHits = 0
        }

        if (activeWatchers.isNotEmpty()) {
            startWatchPollingLoop()
        }
        if (activeVisualRules.isNotEmpty()) {
            startVisualMatcherLoop()
        }

        onVisualUpdate()
        return true
    }

    fun stop() {
        stopLoopsOnly()
        captureEngine.stop()
        isRunning = false
        for (node in ProfileStore.get(context).nodes) {
            node.statusText = when {
                node.isWatchZone && node.hasBaseline -> "Snapshot ready"
                else -> "Idle"
            }
        }
        for (rule in VisualRuleStore.getAll(context)) {
            rule.statusText = "Ready"
        }
        onStateChanged(false)
        onVisualUpdate()
    }

    private fun stopLoopsOnly() {
        autoClickRunnables.values.forEach { mainHandler.removeCallbacks(it) }
        autoClickRunnables.clear()
        synchronized(pendingTapRunnables) {
            pendingTapRunnables.forEach { mainHandler.removeCallbacks(it) }
            pendingTapRunnables.clear()
        }
        watchPollRunnable?.let { mainHandler.removeCallbacks(it) }
        watchPollRunnable = null
        visualPollRunnable?.let { visualHandler?.removeCallbacks(it) }
        visualPollRunnable = null
    }

    fun captureBaseline(node: OverlayNode): Boolean {
        if (!node.isWatchZone) return false
        val captured = captureEngine.withLatestFrame { buf, w, h, rowStride, pixelStride ->
            val step = ChangeDetector.samplingStepForRadius(node.radiusPx)
            val rgb = ChangeDetector.extractCircleRgb(
                buf, w, h, rowStride, pixelStride,
                node.x, node.y, node.radiusPx, step
            )
            val st = watchStates.getOrPut(node.id) { WatchState() }
            synchronized(st) {
                st.referenceRgb = rgb
                st.refX = node.x
                st.refY = node.y
                st.refRadius = node.radiusPx
                st.refStep = step
                st.consecutiveHits = 0
            }
            node.hasBaseline = true
            node.liveChangePercent = 0.0
            node.liveMeanDelta = 0.0
            node.statusText = if (isRunning) "Watching" else "Snapshot ready"
        }
        if (!captured) {
            onStatusMessage("Tap ▶ Start once to grant capture before taking a Snapshot.")
        } else {
            onStatusMessage("Snapshot saved for ${node.name}.")
            mainHandler.post { onVisualUpdate() }
        }
        return captured
    }

    fun clearBaseline(nodeId: String) {
        watchStates.remove(nodeId)
    }

    /**
     * Captures a single frame via a fresh MediaProjection consent token, detects the foreground shape
     * (and optionally picks its dominant color) for [node], then releases the temporary capture session.
     */
    fun captureOneShotShape(
        node: OverlayNode,
        resultCode: Int,
        data: Intent,
        pickDominantColor: Boolean,
        onComplete: (Boolean) -> Unit
    ) {
        if (!captureEngine.start(resultCode, data)) {
            onStatusMessage("Could not start screen capture for shape detection.")
            onComplete(false)
            return
        }
        // Wait briefly so the closing consent dialog is completely gone before sampling
        mainHandler.postDelayed({
            val ok = applyShapeOrColorFromLatestFrame(node, detectShape = true, pickDominantColor = pickDominantColor)
            captureEngine.stop()
            onComplete(ok)
        }, 550L)
    }

    fun captureCurrentFrameBitmap(): Bitmap? = captureEngine.copyLatestFrameToBitmap()

    /**
     * Captures a single full-resolution screenshot using a fresh MediaProjection token,
     * invokes [onComplete] on the main thread with the Bitmap, then releases capture cleanly.
     */
    fun captureOneShotScreenshot(
        resultCode: Int,
        data: Intent,
        delayMs: Long = 550L,
        onComplete: (Bitmap?) -> Unit
    ) {
        if (!captureEngine.start(resultCode, data)) {
            onStatusMessage("Could not start screen capture.")
            onComplete(null)
            return
        }
        mainHandler.postDelayed({
            val bmp = captureEngine.copyLatestFrameToBitmap()
            captureEngine.stop()
            onComplete(bmp)
        }, delayMs)
    }

    /**
     * One-tap false-positive correction: adds the most recently triggered match crop
     * as a negative ("Not This") example to its rule and immediately recompiles its model.
     */
    fun ignoreLastVisualMatch(): Boolean {
        val ruleId = lastMatchedRuleId ?: return false
        val crop = lastMatchedCrop ?: return false
        val rule = VisualRuleStore.find(context, ruleId) ?: return false
        val ex = VisualRuleStore.saveExampleCrop(context, rule.id, crop, isPositive = false)
        rule.negativeExamples.add(ex)
        VisualRuleStore.save(context, notify = true)
        invalidateVisualRuleCache(rule.id)
        lastMatchedCrop = null
        lastMatchedRuleId = null
        onStatusMessage("Added 'Not This' example to ${rule.name} (${rule.negativeExamples.size} negative).")
        return true
    }

    /** Tests a learned VisualRule's response action once at its saved reference position. */
    fun testVisualRuleAction(rule: VisualRule) {
        val service = AutoClickAccessibilityService.instance
        if (service == null) {
            onStatusMessage("Enable Tap Automation Service to test action.")
            return
        }
        val metrics = ScreenUtils.getRealScreenMetrics(context)
        val cx = rule.regionCenterX
        val cy = rule.regionCenterY
        dispatchVisualAction(service, rule, cx, cy, metrics.widthPx, metrics.heightPx)
        onStatusMessage("Tested ${rule.actionType.label} for ${rule.name}.")
    }

    private fun ensureVisualThread(): Handler {
        visualHandler?.let { return it }
        val t = HandlerThread("VisualMatcherThread").apply { start() }
        val h = Handler(t.looper)
        visualThread = t
        visualHandler = h
        return h
    }

    private fun startVisualMatcherLoop() {
        val h = ensureVisualThread()
        val runnable = object : Runnable {
            override fun run() {
                if (!isRunning) return
                evaluateVisualRulesOnce()
                if (isRunning) {
                    h.postDelayed(this, 160L)
                }
            }
        }
        visualPollRunnable = runnable
        h.postDelayed(runnable, 220L)
    }

    private fun evaluateVisualRulesOnce() {
        val now = System.currentTimeMillis()
        if (now < baselineReadyAtMs) return
        val rules = VisualRuleStore.getAll(context).filter { it.enabled && it.positiveExamples.isNotEmpty() }
        if (rules.isEmpty()) return

        var anyUiChange = false
        val profile = ProfileStore.get(context)

        captureEngine.withLatestFrame { buf, frameW, frameH, rowStride, pixelStride ->
            for (rule in rules) {
                if (rule.maxTriggers > 0 && rule.triggerCount >= rule.maxTriggers) {
                    if (rule.statusText != "Done") {
                        rule.statusText = "Done"
                        anyUiChange = true
                    }
                    continue
                }
                val st = visualStates.getOrPut(rule.id) { VisualRuleState() }
                if (now - st.lastPollMs < rule.pollIntervalMs.coerceAtLeast(80)) continue
                st.lastPollMs = now

                val model = compiledModels[rule.id] ?: run {
                    val pos = VisualRuleStore.loadPositiveBitmaps(context, rule)
                    val neg = VisualRuleStore.loadNegativeBitmaps(context, rule)
                    val compiled = VisualTemplateMatcher.compile(rule, pos, neg)
                    pos.forEach { it.recycle() }
                    neg.forEach { it.recycle() }
                    if (compiled != null) compiledModels[rule.id] = compiled
                    compiled
                } ?: continue

                val res = VisualTemplateMatcher.findBestMatch(
                    model, rule, buf, frameW, frameH, rowStride, pixelStride
                )
                rule.liveScore = res.score
                rule.liveRejectedByNeg = res.rejectedByNegative
                rule.lastMatchX = res.matchedX
                rule.lastMatchY = res.matchedY
                rule.lastMatchW = res.matchedW
                rule.lastMatchH = res.matchedH
                anyUiChange = true

                val inCooldown = (now - st.lastTriggerMs) < rule.cooldownMs
                var triggered = false
                if (res.found) {
                    if (!inCooldown) {
                        st.consecutiveHits++
                        if (st.consecutiveHits >= rule.confirmFrames.coerceAtLeast(1)) {
                            triggered = true
                            st.consecutiveHits = 0
                            st.lastTriggerMs = now
                        }
                    }
                } else {
                    st.consecutiveHits = 0
                }

                rule.statusText = when {
                    triggered -> "Matched!"
                    res.rejectedByNegative -> "Ignored (neg)"
                    inCooldown -> "Cooldown"
                    else -> "Scanning"
                }

                if (triggered) {
                    rule.triggerCount++
                    rule.flashUntilMs = now + 600L
                    lastMatchedRuleId = rule.id
                    lastMatchedCrop = captureEngine.cropFromFrame(
                        buf, frameW, frameH, rowStride, pixelStride,
                        res.matchedX, res.matchedY, res.matchedW, res.matchedH
                    )
                    Log.i(
                        "OverlayControl",
                        "VISUAL TRIGGER ${rule.name}: score=${(res.score * 100).toInt()}% at (${res.matchedX},${res.matchedY})"
                    )
                    if (profile.hapticOnTrigger) vibrateShort()
                    val matchCX = res.matchedX + res.matchedW / 2
                    val matchCY = res.matchedY + res.matchedH / 2
                    mainHandler.post {
                        val service = AutoClickAccessibilityService.instance ?: return@post
                        dispatchVisualAction(service, rule, matchCX, matchCY, frameW, frameH)
                    }
                }
            }
        }

        if (anyUiChange) {
            mainHandler.post {
                VisualRuleStore.notifyListeners()
                onVisualUpdate()
            }
        }
    }

    private fun dispatchVisualAction(
        service: AutoClickAccessibilityService,
        rule: VisualRule,
        matchCenterX: Int,
        matchCenterY: Int,
        screenW: Int,
        screenH: Int
    ) {
        val baseX = if (rule.relativeToMatch) matchCenterX else 0
        val baseY = if (rule.relativeToMatch) matchCenterY else 0
        val sx = if (rule.relativeToMatch) 1f else screenW.toFloat() / rule.refScreenW.coerceAtLeast(1)
        val sy = if (rule.relativeToMatch) 1f else screenH.toFloat() / rule.refScreenH.coerceAtLeast(1)
        when (rule.actionType) {
            VisualActionType.TAP -> service.performTap(
                x = baseX + (rule.tapOffsetX * sx).toInt(),
                y = baseY + (rule.tapOffsetY * sy).toInt(),
                doubleTap = false,
                maxWidth = screenW,
                maxHeight = screenH
            )
            VisualActionType.DOUBLE_TAP -> service.performTap(
                x = baseX + (rule.tapOffsetX * sx).toInt(),
                y = baseY + (rule.tapOffsetY * sy).toInt(),
                doubleTap = true,
                maxWidth = screenW,
                maxHeight = screenH
            )
            VisualActionType.LONG_PRESS -> service.performLongPress(
                x = baseX + (rule.tapOffsetX * sx).toInt(),
                y = baseY + (rule.tapOffsetY * sy).toInt(),
                holdMs = rule.actionDurationMs.toLong().coerceAtLeast(350L),
                maxWidth = screenW,
                maxHeight = screenH
            )
            VisualActionType.SLIDE -> service.performSwipe(
                startX = baseX + (rule.slideStartOffsetX * sx).toInt(),
                startY = baseY + (rule.slideStartOffsetY * sy).toInt(),
                endX = baseX + (rule.slideEndOffsetX * sx).toInt(),
                endY = baseY + (rule.slideEndOffsetY * sy).toInt(),
                durationMs = rule.actionDurationMs.toLong().coerceAtLeast(100L),
                maxWidth = screenW,
                maxHeight = screenH
            )
        }
    }

    /** Detects the foreground shape mask inside [node]'s circle from the latest captured frame. */
    fun detectShapeFromLatestFrame(node: OverlayNode): Boolean =
        applyShapeOrColorFromLatestFrame(node, detectShape = true, pickDominantColor = false)

    /** Grabs the dominant foreground shape color inside [node]'s circle for Color Shade Match. */
    fun pickColorFromLatestFrame(node: OverlayNode): Boolean =
        applyShapeOrColorFromLatestFrame(node, detectShape = false, pickDominantColor = true)

    private fun applyShapeOrColorFromLatestFrame(
        node: OverlayNode,
        detectShape: Boolean,
        pickDominantColor: Boolean
    ): Boolean {
        if (!node.isWatchZone) return false
        var success = false
        val hasFrame = captureEngine.withLatestFrame { buf, w, h, rowStride, pixelStride ->
            val step = ChangeDetector.samplingStepForRadius(node.radiusPx)
            val sampled = ChangeDetector.extractCircleSampled(
                buf, w, h, rowStride, pixelStride,
                node.x, node.y, node.radiusPx, step
            )
            val maskResult = ChangeDetector.detectShapeMask(sampled, node.shapeSensitivity)
            val st = watchStates.getOrPut(node.id) { WatchState() }
            synchronized(st) {
                st.referenceRgb = sampled.rgb
                st.normCoords = sampled.normCoords
                st.refX = node.x
                st.refY = node.y
                st.refRadius = node.radiusPx
                st.refStep = step
                st.consecutiveHits = 0
                if (detectShape) {
                    st.shapeMask = maskResult.mask
                }
            }
            node.hasBaseline = true
            if (detectShape) {
                node.useShapeMask = maskResult.maskPixelCount > 0
                node.shapeCoveragePercent = maskResult.coveragePercent
                node.shapePointCount = maskResult.maskPixelCount
                node.shapePreviewPoints = maskResult.previewPoints
            }
            if (pickDominantColor && maskResult.maskPixelCount > 0) {
                val rgb = maskResult.dominantShapeRgb
                node.targetColorHex = String.format("#%02X%02X%02X", rgb[0], rgb[1], rgb[2])
                node.detectionMode = DetectionMode.COLOR_MATCH
            }
            success = maskResult.maskPixelCount > 0
            Log.i(
                "OverlayControl",
                "Shape detected for ${node.name}: ${maskResult.maskPixelCount} pts (${String.format("%.1f", maskResult.coveragePercent)}% of circle) dom=${node.targetColorHex}"
            )
        }

        if (!hasFrame) {
            onStatusMessage("Capture frame unavailable — grant screen capture first.")
            return false
        }
        if (detectShape && success) {
            onStatusMessage("Shape detected (${String.format("%.0f", node.shapeCoveragePercent)}% of circle)!")
        } else if (detectShape) {
            onStatusMessage("No strong shape found — try raising Shape Sensitivity.")
        } else if (pickDominantColor && success) {
            onStatusMessage("Picked shape color ${node.targetColorHex}!")
        }
        mainHandler.post { onVisualUpdate() }
        return success
    }

    /** Flips the current shape mask (foreground <-> background) instantly with no recapture needed. */
    fun invertShapeMask(node: OverlayNode): Boolean {
        val st = watchStates[node.id] ?: return false
        val newCount: Int
        val total: Int
        val preview: FloatArray
        synchronized(st) {
            val mask = st.shapeMask ?: return false
            val coords = st.normCoords ?: return false
            total = mask.size
            if (total == 0) return false
            var count = 0
            for (k in 0 until total) {
                val flipped = !mask[k]
                mask[k] = flipped
                if (flipped) count++
            }
            newCount = count

            val stride = (newCount / 900).coerceAtLeast(1)
            val buf = FloatArray(((newCount + stride - 1) / stride) * 2)
            var pOut = 0
            var seen = 0
            for (k in 0 until total) {
                if (!mask[k]) continue
                if (seen % stride == 0 && pOut + 1 < buf.size && k * 2 + 1 < coords.size) {
                    buf[pOut++] = coords[k * 2]
                    buf[pOut++] = coords[k * 2 + 1]
                }
                seen++
            }
            preview = if (pOut == buf.size) buf else buf.copyOf(pOut)
        }
        node.useShapeMask = newCount > 0
        node.shapePointCount = newCount
        node.shapeCoveragePercent = newCount * 100.0 / total
        node.shapePreviewPoints = preview
        onStatusMessage("Inverted mask: ${String.format("%.0f", node.shapeCoveragePercent)}% selected!")
        mainHandler.post { onVisualUpdate() }
        return true
    }

    fun clearShapeMask(node: OverlayNode) {
        watchStates[node.id]?.let { st ->
            synchronized(st) {
                st.shapeMask = null
                st.normCoords = null
            }
        }
        node.useShapeMask = false
        node.shapeCoveragePercent = 0.0
        node.shapePointCount = 0
        node.shapePreviewPoints = null
        mainHandler.post { onVisualUpdate() }
    }

    fun testNode(node: OverlayNode) {
        val accessibility = AutoClickAccessibilityService.instance
        if (accessibility == null) {
            onStatusMessage("Enable Tap Automation Service to test tap.")
            return
        }
        val metrics = ScreenUtils.getRealScreenMetrics(context)
        val profile = ProfileStore.get(context)

        if (node.isWatchZone) {
            val linked = profile.linkedTargetsFor(node)
            if (linked.isNotEmpty()) {
                node.flashUntilMs = System.currentTimeMillis() + 450L
                scheduleChain(
                    source = node,
                    baseDelayMs = node.triggerDelayMs.toLong(),
                    screenW = metrics.widthPx,
                    screenH = metrics.heightPx,
                    requireRunning = false,
                    visited = setOf(node.id),
                    depth = 0
                )
                onStatusMessage("Testing chain from ${node.name} (${linked.size} link(s)).")
                onVisualUpdate()
            } else if (node.tapCenterIfNoLinks) {
                node.flashUntilMs = System.currentTimeMillis() + 450L
                accessibility.performTap(
                    node.x, node.y,
                    node.doubleTap, node.positionJitterPx,
                    metrics.widthPx, metrics.heightPx
                )
                onStatusMessage("Testing center tap for ${node.name}.")
                onVisualUpdate()
                mainHandler.postDelayed({ onVisualUpdate() }, 480L)
            } else {
                onStatusMessage("Link at least one target to ${node.name} first.")
            }
        } else {
            val linked = profile.linkedTargetsFor(node)
            node.flashUntilMs = System.currentTimeMillis() + 450L
            accessibility.performTap(
                node.x, node.y,
                node.doubleTap, node.positionJitterPx,
                metrics.widthPx, metrics.heightPx
            )
            if (linked.isNotEmpty()) {
                scheduleChain(
                    source = node,
                    baseDelayMs = node.triggerDelayMs.toLong(),
                    screenW = metrics.widthPx,
                    screenH = metrics.heightPx,
                    requireRunning = false,
                    visited = setOf(node.id),
                    depth = 0
                )
                onStatusMessage("Testing ${node.name} + ${linked.size} chained target(s).")
            }
            onVisualUpdate()
            mainHandler.postDelayed({ onVisualUpdate() }, 480L)
        }
    }

    private fun scheduleAutoClick(node: OverlayNode, initialDelayMs: Long, screenW: Int, screenH: Int) {
        val runnable = object : Runnable {
            override fun run() {
                if (!isRunning || !node.enabled || !node.autoRepeatOnTimer) {
                    node.statusText = if (!node.enabled) "Paused" else "Idle"
                    return
                }
                if (node.maxClicks > 0 && node.clickCount >= node.maxClicks) {
                    node.statusText = "Done"
                    onVisualUpdate()
                    return
                }
                val service = AutoClickAccessibilityService.instance ?: return
                node.flashUntilMs = System.currentTimeMillis() + 450L
                service.performTap(
                    node.x, node.y,
                    doubleTap = node.doubleTap,
                    jitterPx = node.positionJitterPx,
                    maxWidth = screenW,
                    maxHeight = screenH
                )
                node.clickCount++
                // Also fire any downstream Clicker/Watcher chain linked to this timer Clicker!
                if (node.linkedClickers.isNotEmpty()) {
                    scheduleChain(
                        source = node,
                        baseDelayMs = node.triggerDelayMs.toLong(),
                        screenW = screenW,
                        screenH = screenH,
                        requireRunning = true,
                        visited = setOf(node.id),
                        depth = 0
                    )
                }
                onVisualUpdate()
                mainHandler.postDelayed({ onVisualUpdate() }, 480L)

                var delay = node.intervalMs.toLong()
                if (node.intervalJitterMs > 0) {
                    delay += Random.nextInt(-node.intervalJitterMs, node.intervalJitterMs + 1)
                    delay = delay.coerceAtLeast(40L)
                }
                mainHandler.postDelayed(this, delay)
            }
        }
        autoClickRunnables[node.id] = runnable
        mainHandler.postDelayed(runnable, initialDelayMs)
    }

    private fun startWatchPollingLoop() {
        val poll = object : Runnable {
            override fun run() {
                if (!isRunning) return
                captureEngine.withLatestFrame { buf, w, h, rowStride, pixelStride ->
                    evaluateWatchZones(buf, w, h, rowStride, pixelStride)
                }
                mainHandler.postDelayed(this, 60L)
            }
        }
        watchPollRunnable = poll
        mainHandler.postDelayed(poll, 80L)
    }

    private fun handleCaptureFrame(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ) {
        if (!isRunning) return
        evaluateWatchZones(buffer, width, height, rowStride, pixelStride)
    }

    @Synchronized
    private fun evaluateWatchZones(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ) {
        val now = System.currentTimeMillis()
        if (now < baselineReadyAtMs) return

        val profile = ProfileStore.get(context)
        val watchNodes = profile.watchers.filter { it.enabled }
        var anyUiUpdate = false

        for (node in watchNodes) {
            if (node.maxClicks > 0 && node.triggerCount >= node.maxClicks) {
                if (node.statusText != "Done") {
                    node.statusText = "Done"
                    anyUiUpdate = true
                }
                continue
            }

            val st = watchStates.getOrPut(node.id) { WatchState() }
            val minPoll = node.intervalMs.coerceAtLeast(40)
            if (now - st.lastSampleMs < minPoll) continue
            st.lastSampleMs = now

            val step = ChangeDetector.samplingStepForRadius(node.radiusPx)
            val currentRgb = ChangeDetector.extractCircleRgb(
                buffer, width, height, rowStride, pixelStride,
                node.x, node.y, node.radiusPx, step
            )

            val needsInit = st.referenceRgb == null ||
                st.refX != node.x ||
                st.refY != node.y ||
                st.refRadius != node.radiusPx ||
                st.refStep != step

            if (needsInit) {
                st.referenceRgb = currentRgb
                st.refX = node.x
                st.refY = node.y
                st.refRadius = node.radiusPx
                st.refStep = step
                st.consecutiveHits = 0
                // If user enabled Shape Mask without a cached mask yet, auto-detect from first clean frame!
                if (node.useShapeMask && st.shapeMask?.size != (currentRgb.size / 3)) {
                    val sampled = ChangeDetector.extractCircleSampled(
                        buffer, width, height, rowStride, pixelStride,
                        node.x, node.y, node.radiusPx, step
                    )
                    val mr = ChangeDetector.detectShapeMask(sampled, node.shapeSensitivity)
                    st.shapeMask = mr.mask
                    node.shapeCoveragePercent = mr.coveragePercent
                    node.shapePointCount = mr.maskPixelCount
                    node.shapePreviewPoints = mr.previewPoints
                    Log.i("OverlayControl", "Auto shape mask for ${node.name}: ${mr.maskPixelCount} pts (${String.format("%.1f", mr.coveragePercent)}%)")
                } else if (!node.useShapeMask) {
                    st.shapeMask = null
                }
                node.hasBaseline = true
                node.liveChangePercent = 0.0
                node.liveMeanDelta = 0.0
                node.statusText = "Watching"
                anyUiUpdate = true
                continue
            }

            val ref = st.referenceRgb ?: continue
            val activeMask = if (node.useShapeMask && st.shapeMask?.size == (currentRgb.size / 3)) st.shapeMask else null
            val result = if (node.detectionMode == DetectionMode.COLOR_MATCH) {
                val targetColor = runCatching { Color.parseColor(node.targetColorHex) }.getOrDefault(Color.BLUE)
                ChangeDetector.measureColorMatch(
                    currentRgb = currentRgb,
                    targetR = Color.red(targetColor),
                    targetG = Color.green(targetColor),
                    targetB = Color.blue(targetColor),
                    shadeTolerance = node.shadeTolerance,
                    shapeMask = activeMask
                )
            } else {
                ChangeDetector.compareRgbArrays(ref, currentRgb, node.pixelTolerance, activeMask)
            }
            node.liveChangePercent = result.changedPercent
            node.liveMeanDelta = result.meanDelta
            anyUiUpdate = true

            val inCooldown = (now - st.lastTriggerMs) < node.cooldownMs
            var triggered = false

            if (result.changedPercent >= node.changeThresholdPercent) {
                if (!inCooldown) {
                    st.consecutiveHits++
                    if (st.consecutiveHits >= node.confirmFrames) {
                        triggered = true
                        st.consecutiveHits = 0
                        st.lastTriggerMs = now
                    }
                }
            } else {
                st.consecutiveHits = 0
            }

            node.statusText = when {
                triggered -> "Triggered!"
                inCooldown -> "Cooldown"
                else -> "Watching"
            }

            if (node.detectionMode == DetectionMode.FRAME_TO_FRAME) {
                st.referenceRgb = currentRgb
            }

            if (triggered) {
                node.triggerCount++
                node.flashUntilMs = now + 450L
                Log.i("OverlayControl", "TRIGGER ${node.name}: delta=${String.format("%.2f", result.changedPercent)}% >= ${node.changeThresholdPercent}% (mean=${String.format("%.1f", result.meanDelta)})")
                if (profile.hapticOnTrigger) vibrateShort()
                fireWatchTrigger(node, width, height)

                if (node.recaptureAfterTrigger && node.detectionMode == DetectionMode.BASELINE_CHANGE) {
                    st.referenceRgb = currentRgb
                }
            }
        }

        if (anyUiUpdate) {
            mainHandler.post { onVisualUpdate() }
        }
    }

    private fun fireWatchTrigger(watcher: OverlayNode, screenW: Int, screenH: Int) {
        val profile = ProfileStore.get(context)
        val linked = profile.linkedTargetsFor(watcher)
        val burst = watcher.burstCount.coerceAtLeast(1)
        val gap = watcher.burstGapMs.coerceAtLeast(20).toLong()
        var cursorMs = watcher.triggerDelayMs.toLong()

        if (linked.isNotEmpty()) {
            for (b in 0 until burst) {
                cursorMs = scheduleChain(
                    source = watcher,
                    baseDelayMs = cursorMs,
                    screenW = screenW,
                    screenH = screenH,
                    requireRunning = true,
                    visited = setOf(watcher.id),
                    depth = 0
                )
                if (b + 1 < burst) cursorMs += gap
            }
        } else if (watcher.tapCenterIfNoLinks) {
            for (i in 0 until burst) {
                val offset = cursorMs + i * gap
                scheduleTrackedRunnable(offset) {
                    if (!isRunning || !watcher.enabled) return@scheduleTrackedRunnable
                    val service = AutoClickAccessibilityService.instance ?: return@scheduleTrackedRunnable
                    watcher.flashUntilMs = System.currentTimeMillis() + 450L
                    service.performTap(
                        watcher.x, watcher.y,
                        doubleTap = watcher.doubleTap,
                        jitterPx = watcher.positionJitterPx,
                        maxWidth = screenW,
                        maxHeight = screenH
                    )
                    watcher.clickCount++
                    onVisualUpdate()
                    mainHandler.postDelayed({ onVisualUpdate() }, 480L)
                }
            }
        }
    }

    /**
     * Recursively executes a node's outgoing links (Clickers and/or other Watchers) in exact order
     * with cycle protection (maxDepth = 16) so accidental A -> B -> A loops never hang.
     */
    private fun scheduleChain(
        source: OverlayNode,
        baseDelayMs: Long,
        screenW: Int,
        screenH: Int,
        requireRunning: Boolean,
        visited: Set<String>,
        depth: Int
    ): Long {
        if (depth >= 16) return baseDelayMs
        val profile = ProfileStore.get(context)
        val targets = profile.linkedTargetsFor(source)
        var elapsed = baseDelayMs

        for ((index, pair) in targets.withIndex()) {
            val (link, target) = pair
            if (target.id in visited) continue // prevent infinite cycle

            // Keep tiny 60ms spacing between sequential taps if both delays are 0ms
            val wait = if (index > 0 && link.delayBeforeMs == 0) 60L else link.delayBeforeMs.toLong()
            elapsed += wait

            val nextVisited = visited + target.id
            scheduleTrackedRunnable(elapsed) {
                if (requireRunning && (!isRunning || !source.enabled || !target.enabled)) return@scheduleTrackedRunnable
                val service = AutoClickAccessibilityService.instance ?: return@scheduleTrackedRunnable
                target.flashUntilMs = System.currentTimeMillis() + 450L

                if (target.isClicker) {
                    service.performTap(
                        target.x, target.y,
                        doubleTap = target.doubleTap,
                        jitterPx = target.positionJitterPx,
                        maxWidth = screenW,
                        maxHeight = screenH
                    )
                    if (requireRunning) {
                        target.clickCount++
                        source.clickCount++
                    }
                    Log.i("OverlayControl", "CHAIN ${source.name} -> ${target.name} (${target.x}, ${target.y})")
                } else {
                    // Target is another Watcher: flash it & fire its downstream chain (or center tap if unlinked)
                    if (requireRunning) target.triggerCount++
                    Log.i("OverlayControl", "CHAIN ${source.name} -> Watcher ${target.name}")
                    if (target.linkedClickers.isEmpty() && target.tapCenterIfNoLinks) {
                        service.performTap(
                            target.x, target.y,
                            doubleTap = target.doubleTap,
                            jitterPx = target.positionJitterPx,
                            maxWidth = screenW,
                            maxHeight = screenH
                        )
                    }
                }
                onVisualUpdate()
                mainHandler.postDelayed({ onVisualUpdate() }, 480L)

                // Follow downstream links (e.g. C1 -> C2 -> C3 or W1 -> W2 -> C4)
                if (target.linkedClickers.isNotEmpty()) {
                    scheduleChain(
                        source = target,
                        baseDelayMs = target.triggerDelayMs.toLong(),
                        screenW = screenW,
                        screenH = screenH,
                        requireRunning = requireRunning,
                        visited = nextVisited,
                        depth = depth + 1
                    )
                }
            }
            if (target.isClicker && target.doubleTap) elapsed += 90L
        }
        return elapsed
    }

    private fun scheduleTrackedRunnable(delayMs: Long, action: () -> Unit) {
        lateinit var wrapper: Runnable
        wrapper = Runnable {
            synchronized(pendingTapRunnables) {
                pendingTapRunnables.remove(wrapper)
            }
            action()
        }
        synchronized(pendingTapRunnables) {
            pendingTapRunnables.add(wrapper)
        }
        mainHandler.postDelayed(wrapper, delayMs.coerceAtLeast(0L))
    }

    private fun vibrateShort() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(25L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    fun release() {
        stop()
        watchStates.clear()
        visualStates.clear()
        compiledModels.clear()
        try { visualThread?.quitSafely() } catch (_: Throwable) {}
        visualThread = null
        visualHandler = null
    }
}
