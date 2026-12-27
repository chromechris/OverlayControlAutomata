package com.overlaycontrol.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class NodeKind { AUTO_CLICK, WATCH_ZONE }
enum class DetectionMode { BASELINE_CHANGE, FRAME_TO_FRAME, COLOR_MATCH }

/**
 * Connects a Pixel Watcher (WATCH_ZONE) to an existing Clicker (AUTO_CLICK) in execution order.
 */
data class LinkedClicker(
    val clickerId: String,
    var delayBeforeMs: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("clickerId", clickerId)
        put("delayBeforeMs", delayBeforeMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): LinkedClicker = LinkedClicker(
            clickerId = obj.optString("clickerId", ""),
            delayBeforeMs = obj.optInt("delayBeforeMs", 0).coerceIn(0, 30_000)
        )
    }
}

data class OverlayNode(
    val id: String = UUID.randomUUID().toString(),
    var name: String = "Node",
    var kind: NodeKind = NodeKind.AUTO_CLICK,
    var enabled: Boolean = true,
    var colorHex: String = "#22D3EE",

    // Center coordinates in physical screen pixels
    var x: Int = 540,
    var y: Int = 960,

    // WatchZone geometry & graphic change detection
    var radiusPx: Int = 110,
    var detectionMode: DetectionMode = DetectionMode.BASELINE_CHANGE,
    var pixelTolerance: Int = 25,
    var changeThresholdPercent: Double = 8.0,
    var confirmFrames: Int = 1,
    var cooldownMs: Int = 600,
    var recaptureAfterTrigger: Boolean = false,

    // Color Shade Match settings (used when detectionMode == COLOR_MATCH)
    var targetColorHex: String = "#0010E6", // default deep blue
    var shadeTolerance: Int = 42,           // 10..120

    // Auto Shape Mask settings (detects foreground shape/path & ignores background!)
    var useShapeMask: Boolean = false,
    var shapeSensitivity: Int = 45,         // 10..100 (higher = catches subtler shape edges)

    // Outgoing trigger delay before this node starts firing its linked targets (0 = Automatic / immediate)
    var triggerDelayMs: Int = 0,

    // WatchZone -> Clicker/Watcher links (ordered execution: #1 -> #2 -> #3...)
    var linkedClickers: MutableList<LinkedClicker> = mutableListOf(),
    var tapCenterIfNoLinks: Boolean = true,
    var burstCount: Int = 1,
    var burstGapMs: Int = 80,

    // Clicker behavior
    var autoRepeatOnTimer: Boolean = true,
    var doubleTap: Boolean = false,
    var intervalMs: Int = 500,
    var intervalJitterMs: Int = 0,
    var positionJitterPx: Int = 0,
    var maxClicks: Int = 0, // 0 = unlimited

    // Runtime-only state (not persisted)
    @Transient var liveChangePercent: Double = 0.0,
    @Transient var liveMeanDelta: Double = 0.0,
    @Transient var hasBaseline: Boolean = false,
    @Transient var shapeCoveragePercent: Double = 0.0,
    @Transient var shapePointCount: Int = 0,
    @Transient var shapePreviewPoints: FloatArray? = null, // normalized [-1..1] pairs (x,y) relative to center/radius
    @Transient var clickCount: Int = 0,
    @Transient var triggerCount: Int = 0,
    @Transient var statusText: String = "Idle",
    @Transient var flashUntilMs: Long = 0L
) {
    val isWatchZone: Boolean get() = kind == NodeKind.WATCH_ZONE
    val isClicker: Boolean get() = kind == NodeKind.AUTO_CLICK

    fun isLinkedTo(clickerId: String): Boolean =
        linkedClickers.any { it.clickerId == clickerId }

    fun linkOf(clickerId: String): LinkedClicker? =
        linkedClickers.firstOrNull { it.clickerId == clickerId }

    fun setLinked(clickerId: String, linked: Boolean, defaultDelayMs: Int = 0) {
        if (linked) {
            if (!isLinkedTo(clickerId)) {
                linkedClickers.add(LinkedClicker(clickerId, defaultDelayMs))
            }
        } else {
            linkedClickers.removeAll { it.clickerId == clickerId }
        }
    }

    fun moveLinkUp(clickerId: String): Boolean {
        val idx = linkedClickers.indexOfFirst { it.clickerId == clickerId }
        if (idx <= 0) return false
        val item = linkedClickers.removeAt(idx)
        linkedClickers.add(idx - 1, item)
        return true
    }

    fun moveLinkDown(clickerId: String): Boolean {
        val idx = linkedClickers.indexOfFirst { it.clickerId == clickerId }
        if (idx < 0 || idx >= linkedClickers.lastIndex) return false
        val item = linkedClickers.removeAt(idx)
        linkedClickers.add(idx + 1, item)
        return true
    }

    fun duplicate(offsetPx: Int = 64): OverlayNode = copy(
        id = UUID.randomUUID().toString(),
        name = "$name Copy",
        x = x + offsetPx,
        y = y + offsetPx,
        linkedClickers = linkedClickers.map { it.copy() }.toMutableList(),
        liveChangePercent = 0.0,
        liveMeanDelta = 0.0,
        hasBaseline = false,
        shapeCoveragePercent = 0.0,
        shapePointCount = 0,
        shapePreviewPoints = null,
        clickCount = 0,
        triggerCount = 0,
        statusText = "Idle",
        flashUntilMs = 0L
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("kind", kind.name)
        put("enabled", enabled)
        put("colorHex", colorHex)
        put("x", x)
        put("y", y)
        put("radiusPx", radiusPx)
        put("detectionMode", detectionMode.name)
        put("pixelTolerance", pixelTolerance)
        put("changeThresholdPercent", changeThresholdPercent)
        put("confirmFrames", confirmFrames)
        put("cooldownMs", cooldownMs)
        put("recaptureAfterTrigger", recaptureAfterTrigger)
        put("targetColorHex", targetColorHex)
        put("shadeTolerance", shadeTolerance)
        put("useShapeMask", useShapeMask)
        put("shapeSensitivity", shapeSensitivity)
        put("triggerDelayMs", triggerDelayMs)
        val linksArr = JSONArray()
        linkedClickers.forEach { linksArr.put(it.toJson()) }
        put("linkedClickers", linksArr)
        put("tapCenterIfNoLinks", tapCenterIfNoLinks)
        put("burstCount", burstCount)
        put("burstGapMs", burstGapMs)
        put("autoRepeatOnTimer", autoRepeatOnTimer)
        put("doubleTap", doubleTap)
        put("intervalMs", intervalMs)
        put("intervalJitterMs", intervalJitterMs)
        put("positionJitterPx", positionJitterPx)
        put("maxClicks", maxClicks)
    }

    companion object {
        val COLOR_PRESETS: List<Pair<String, String>> = listOf(
            "Blue" to "#0010E6",
            "White" to "#F5F5F5",
            "Green" to "#22C55E",
            "Red" to "#EF4444",
            "Yellow" to "#FACC15",
            "Cyan" to "#22D3EE",
            "Purple" to "#A855F7",
            "Orange" to "#F97316"
        )

        fun fromJson(obj: JSONObject): OverlayNode {
            val links = mutableListOf<LinkedClicker>()
            val linksArr = obj.optJSONArray("linkedClickers")
            if (linksArr != null) {
                for (i in 0 until linksArr.length()) {
                    val item = linksArr.optJSONObject(i) ?: continue
                    val lc = LinkedClicker.fromJson(item)
                    if (lc.clickerId.isNotBlank()) links.add(lc)
                }
            }

            return OverlayNode(
                id = obj.optString("id", UUID.randomUUID().toString()),
                name = obj.optString("name", "Node"),
                kind = parseEnum(obj.optString("kind"), NodeKind.AUTO_CLICK),
                enabled = obj.optBoolean("enabled", true),
                colorHex = obj.optString("colorHex", "#22D3EE"),
                x = obj.optInt("x", 540),
                y = obj.optInt("y", 960),
                radiusPx = obj.optInt("radiusPx", 110).coerceIn(24, 600),
                detectionMode = parseEnum(obj.optString("detectionMode"), DetectionMode.BASELINE_CHANGE),
                pixelTolerance = obj.optInt("pixelTolerance", 25).coerceIn(1, 255),
                changeThresholdPercent = obj.optDouble("changeThresholdPercent", 8.0).coerceIn(0.5, 100.0),
                confirmFrames = obj.optInt("confirmFrames", 1).coerceIn(1, 30),
                cooldownMs = obj.optInt("cooldownMs", 600).coerceIn(0, 60_000),
                recaptureAfterTrigger = obj.optBoolean("recaptureAfterTrigger", false),
                targetColorHex = obj.optString("targetColorHex", "#0010E6"),
                shadeTolerance = obj.optInt("shadeTolerance", 42).coerceIn(10, 120),
                useShapeMask = obj.optBoolean("useShapeMask", false),
                shapeSensitivity = obj.optInt("shapeSensitivity", 45).coerceIn(10, 100),
                triggerDelayMs = obj.optInt("triggerDelayMs", 0).coerceIn(0, 30_000),
                linkedClickers = links,
                tapCenterIfNoLinks = obj.optBoolean("tapCenterIfNoLinks", true),
                burstCount = obj.optInt("burstCount", 1).coerceIn(1, 50),
                burstGapMs = obj.optInt("burstGapMs", 80).coerceIn(20, 10_000),
                autoRepeatOnTimer = obj.optBoolean("autoRepeatOnTimer", true),
                doubleTap = obj.optBoolean("doubleTap", false),
                intervalMs = obj.optInt("intervalMs", 500).coerceIn(40, 3_600_000),
                intervalJitterMs = obj.optInt("intervalJitterMs", 0).coerceIn(0, 60_000),
                positionJitterPx = obj.optInt("positionJitterPx", 0).coerceIn(0, 200),
                maxClicks = obj.optInt("maxClicks", 0).coerceIn(0, 1_000_000)
            )
        }

        private inline fun <reified T : Enum<T>> parseEnum(raw: String, fallback: T): T =
            runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)

        fun formatPct(value: Double): String =
            if (value % 1.0 == 0.0) value.toInt().toString() else String.format("%.1f", value)

        /** Plain-English hint explaining what a given Trigger % means in practice. */
        fun describeThresholdPct(pct: Double, mode: DetectionMode, hasMask: Boolean): String = when {
            mode == DetectionMode.COLOR_MATCH && hasMask ->
                "Fires when ${formatPct(pct)}% of the detected shape matches your target shade."
            mode == DetectionMode.COLOR_MATCH ->
                "Fires when ${formatPct(pct)}% of the circle matches your target color shade."
            hasMask ->
                "Fires when ${formatPct(pct)}% of the detected shape changes (background ignored)."
            pct <= 3.0 -> "Tiny change (dot, badge, or small icon appears)"
            pct <= 10.0 -> "Small change (indicator light, text number, or icon swap)"
            pct <= 25.0 -> "Medium change (button lights up or small popup)"
            pct <= 55.0 -> "Large change (half the circle changes color/graphic)"
            else -> "Major change (almost the entire circle transforms)"
        }
    }
}
