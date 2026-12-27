package com.overlaycontrol.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class VisualActionType(val label: String, val badge: String) {
    TAP("Tap", "TAP"),
    DOUBLE_TAP("Double Tap", "2× TAP"),
    LONG_PRESS("Long Press", "HOLD"),
    SLIDE("Slide / Swipe", "SLIDE")
}

enum class VisualMatchMode(val label: String, val hint: String) {
    SHAPE_AND_COLOR(
        "Shape + Color",
        "Best all-around: recognizes both the icon/button shape and its color."
    ),
    SHAPE_ONLY(
        "Shape Only",
        "Ignores color/theme shifts — best when the button changes tint, glow, or dark/light state."
    ),
    STRICT(
        "Strict",
        "Closest match to brightness and color — best for preventing similar-looking false triggers."
    )
}

enum class VisualSearchScope(val label: String, val hint: String) {
    LOCAL(
        "Near Spot",
        "Fast scan around the original spot (tolerates shifting/layout offsets)."
    ),
    FULL_SCREEN(
        "Whole Screen",
        "Finds the button anywhere on screen (scrolling lists, popups, dynamic positions)."
    )
}

data class VisualExample(
    val id: String = UUID.randomUUID().toString(),
    val fileName: String,
    val width: Int,
    val height: Int,
    val isPositive: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("fileName", fileName)
        put("width", width)
        put("height", height)
        put("isPositive", isPositive)
        put("createdAtMs", createdAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): VisualExample = VisualExample(
            id = obj.optString("id", UUID.randomUUID().toString()),
            fileName = obj.optString("fileName", ""),
            width = obj.optInt("width", 1).coerceAtLeast(1),
            height = obj.optInt("height", 1).coerceAtLeast(1),
            isPositive = obj.optBoolean("isPositive", true),
            createdAtMs = obj.optLong("createdAtMs", 0L)
        )
    }
}

/**
 * A user-taught visual trigger + response action learned from one or more screenshots.
 * Supports slight visual variations via multi-feature matching (Sobel edges + NCC + color),
 * multi-state positive examples with stability weighting, and negative rejection examples.
 */
data class VisualRule(
    val id: String = UUID.randomUUID().toString(),
    var name: String = "Visual Action",
    var enabled: Boolean = true,

    // Reference bounding box on the original screenshot (physical screen pixels)
    var regionX: Int = 400,
    var regionY: Int = 800,
    var regionW: Int = 200,
    var regionH: Int = 100,
    var refScreenW: Int = 1080,
    var refScreenH: Int = 2400,

    // Desired response when recognized
    var actionType: VisualActionType = VisualActionType.TAP,
    // If true, offsets the tap/slide by how far the match moved from (regionX, regionY)
    var relativeToMatch: Boolean = true,

    // Tap / Double-Tap / Long-Press target offset relative to box center (or absolute when !relativeToMatch)
    var tapOffsetX: Int = 0,
    var tapOffsetY: Int = 0,

    // Slide start/end offsets relative to box center (or absolute screen coords when !relativeToMatch)
    var slideStartOffsetX: Int = -120,
    var slideStartOffsetY: Int = 0,
    var slideEndOffsetX: Int = 120,
    var slideEndOffsetY: Int = 0,

    // Duration for LONG_PRESS (default ~600ms) or SLIDE (default ~320ms)
    var actionDurationMs: Int = 320,

    // Matching & learning settings
    var matchMode: VisualMatchMode = VisualMatchMode.SHAPE_AND_COLOR,
    var searchScope: VisualSearchScope = VisualSearchScope.LOCAL,
    var searchMarginPx: Int = 160,
    var confidenceThreshold: Float = 0.72f, // 0.45..0.96
    var allowScaleTolerance: Boolean = false,
    var confirmFrames: Int = 2,
    var cooldownMs: Int = 1200,
    var pollIntervalMs: Int = 240,
    var maxTriggers: Int = 0, // 0 = unlimited

    // Learned state examples (stored privately under filesDir/visual_rules/)
    var positiveExamples: MutableList<VisualExample> = mutableListOf(),
    var negativeExamples: MutableList<VisualExample> = mutableListOf(),

    // Runtime-only telemetry (not persisted)
    @Transient var liveScore: Float = 0f,
    @Transient var liveRejectedByNeg: Boolean = false,
    @Transient var lastMatchX: Int = 0,
    @Transient var lastMatchY: Int = 0,
    @Transient var lastMatchW: Int = 0,
    @Transient var lastMatchH: Int = 0,
    @Transient var triggerCount: Int = 0,
    @Transient var statusText: String = "Ready",
    @Transient var flashUntilMs: Long = 0L
) {
    val regionCenterX: Int get() = regionX + regionW / 2
    val regionCenterY: Int get() = regionY + regionH / 2
    val primaryExample: VisualExample? get() = positiveExamples.firstOrNull()
    val thresholdPercent: Int get() = (confidenceThreshold * 100f).toInt()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("enabled", enabled)
        put("regionX", regionX)
        put("regionY", regionY)
        put("regionW", regionW)
        put("regionH", regionH)
        put("refScreenW", refScreenW)
        put("refScreenH", refScreenH)
        put("actionType", actionType.name)
        put("relativeToMatch", relativeToMatch)
        put("tapOffsetX", tapOffsetX)
        put("tapOffsetY", tapOffsetY)
        put("slideStartOffsetX", slideStartOffsetX)
        put("slideStartOffsetY", slideStartOffsetY)
        put("slideEndOffsetX", slideEndOffsetX)
        put("slideEndOffsetY", slideEndOffsetY)
        put("actionDurationMs", actionDurationMs)
        put("matchMode", matchMode.name)
        put("searchScope", searchScope.name)
        put("searchMarginPx", searchMarginPx)
        put("confidenceThreshold", confidenceThreshold.toDouble())
        put("allowScaleTolerance", allowScaleTolerance)
        put("confirmFrames", confirmFrames)
        put("cooldownMs", cooldownMs)
        put("pollIntervalMs", pollIntervalMs)
        put("maxTriggers", maxTriggers)
        put("positiveExamples", JSONArray().apply { positiveExamples.forEach { put(it.toJson()) } })
        put("negativeExamples", JSONArray().apply { negativeExamples.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(obj: JSONObject): VisualRule {
            val pos = mutableListOf<VisualExample>()
            obj.optJSONArray("positiveExamples")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let {
                        val ex = VisualExample.fromJson(it)
                        if (ex.fileName.isNotBlank()) pos.add(ex)
                    }
                }
            }
            val neg = mutableListOf<VisualExample>()
            obj.optJSONArray("negativeExamples")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let {
                        val ex = VisualExample.fromJson(it)
                        if (ex.fileName.isNotBlank()) neg.add(ex)
                    }
                }
            }
            return VisualRule(
                id = obj.optString("id", UUID.randomUUID().toString()),
                name = obj.optString("name", "Visual Action"),
                enabled = obj.optBoolean("enabled", true),
                regionX = obj.optInt("regionX", 400),
                regionY = obj.optInt("regionY", 800),
                regionW = obj.optInt("regionW", 200).coerceAtLeast(20),
                regionH = obj.optInt("regionH", 100).coerceAtLeast(20),
                refScreenW = obj.optInt("refScreenW", 1080).coerceAtLeast(100),
                refScreenH = obj.optInt("refScreenH", 2400).coerceAtLeast(100),
                actionType = parseEnum(obj.optString("actionType"), VisualActionType.TAP),
                relativeToMatch = obj.optBoolean("relativeToMatch", true),
                tapOffsetX = obj.optInt("tapOffsetX", 0),
                tapOffsetY = obj.optInt("tapOffsetY", 0),
                slideStartOffsetX = obj.optInt("slideStartOffsetX", -120),
                slideStartOffsetY = obj.optInt("slideStartOffsetY", 0),
                slideEndOffsetX = obj.optInt("slideEndOffsetX", 120),
                slideEndOffsetY = obj.optInt("slideEndOffsetY", 0),
                actionDurationMs = obj.optInt("actionDurationMs", 320).coerceIn(80, 5000),
                matchMode = parseEnum(obj.optString("matchMode"), VisualMatchMode.SHAPE_AND_COLOR),
                searchScope = parseEnum(obj.optString("searchScope"), VisualSearchScope.LOCAL),
                searchMarginPx = obj.optInt("searchMarginPx", 160).coerceIn(40, 800),
                confidenceThreshold = obj.optDouble("confidenceThreshold", 0.72).toFloat().coerceIn(0.45f, 0.96f),
                allowScaleTolerance = obj.optBoolean("allowScaleTolerance", false),
                confirmFrames = obj.optInt("confirmFrames", 2).coerceIn(1, 10),
                cooldownMs = obj.optInt("cooldownMs", 1200).coerceIn(100, 60_000),
                pollIntervalMs = obj.optInt("pollIntervalMs", 240).coerceIn(80, 5000),
                maxTriggers = obj.optInt("maxTriggers", 0).coerceIn(0, 1_000_000),
                positiveExamples = pos,
                negativeExamples = neg
            )
        }

        private inline fun <reified T : Enum<T>> parseEnum(raw: String, fallback: T): T =
            runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
    }
}
