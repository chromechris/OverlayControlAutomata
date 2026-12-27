package com.overlaycontrol.app.model

import org.json.JSONArray
import org.json.JSONObject

data class SavedSetup(
    val id: String,
    val name: String,
    val savedAtMs: Long,
    val watcherCount: Int,
    val clickerCount: Int,
    val profileJson: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("savedAtMs", savedAtMs)
        put("watcherCount", watcherCount)
        put("clickerCount", clickerCount)
        put("profileJson", profileJson)
    }

    companion object {
        fun fromJson(obj: JSONObject): SavedSetup = SavedSetup(
            id = obj.optString("id", ""),
            name = obj.optString("name", "Saved Setup"),
            savedAtMs = obj.optLong("savedAtMs", 0L),
            watcherCount = obj.optInt("watcherCount", 0),
            clickerCount = obj.optInt("clickerCount", 0),
            profileJson = obj.optString("profileJson", "")
        )
    }
}

data class AppProfile(
    var overlayOpacity: Float = 0.92f,
    var showLabels: Boolean = true,
    var showConnectors: Boolean = true,
    var hapticOnTrigger: Boolean = true,
    val nodes: MutableList<OverlayNode> = mutableListOf()
) {
    val watchers: List<OverlayNode> get() = nodes.filter { it.isWatchZone }
    val clickers: List<OverlayNode> get() = nodes.filter { it.isClicker }

    /** Returns ordered outgoing linked targets (Clickers and/or other Watchers) for ANY node. */
    fun linkedTargetsFor(source: OverlayNode): List<Pair<LinkedClicker, OverlayNode>> {
        val byId = nodes.associateBy { it.id }
        return source.linkedClickers.mapNotNull { link ->
            val target = byId[link.clickerId] ?: return@mapNotNull null
            if (target.id == source.id) return@mapNotNull null
            link to target
        }
    }

    /** Backwards-compatible alias. */
    fun linkedClickerNodesFor(watcher: OverlayNode): List<Pair<LinkedClicker, OverlayNode>> =
        linkedTargetsFor(watcher)

    /** Returns every node (Watcher OR Clicker) that currently triggers [nodeId], with 1-based step index. */
    fun controllersOf(nodeId: String): List<Pair<OverlayNode, Int>> {
        val result = mutableListOf<Pair<OverlayNode, Int>>()
        for (n in nodes) {
            val idx = n.linkedClickers.indexOfFirst { it.clickerId == nodeId }
            if (idx >= 0) result.add(n to (idx + 1))
        }
        return result
    }

    /** Backwards-compatible alias. */
    fun watchersControlling(clickerId: String): List<Pair<OverlayNode, Int>> =
        controllersOf(clickerId)

    /** Removes self-links and any stale links pointing to deleted nodes. */
    fun pruneBrokenLinks() {
        val validIds = nodes.map { it.id }.toSet()
        for (n in nodes) {
            n.linkedClickers.removeAll { it.clickerId !in validIds || it.clickerId == n.id }
        }
    }

    fun shortCode(node: OverlayNode): String {
        return if (node.isWatchZone) {
            val idx = watchers.indexOfFirst { it.id == node.id }
            "W${if (idx >= 0) idx + 1 else 1}"
        } else {
            val idx = clickers.indexOfFirst { it.id == node.id }
            "C${if (idx >= 0) idx + 1 else 1}"
        }
    }

    fun toJsonString(): String = JSONObject().apply {
        put("overlayOpacity", overlayOpacity.toDouble())
        put("showLabels", showLabels)
        put("showConnectors", showConnectors)
        put("hapticOnTrigger", hapticOnTrigger)
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        put("nodes", arr)
    }.toString(2)

    companion object {
        fun fromJsonString(json: String): AppProfile {
            val obj = JSONObject(json)
            val profile = AppProfile(
                overlayOpacity = obj.optDouble("overlayOpacity", 0.92).toFloat().coerceIn(0.2f, 1.0f),
                showLabels = obj.optBoolean("showLabels", true),
                showConnectors = obj.optBoolean("showConnectors", true),
                hapticOnTrigger = obj.optBoolean("hapticOnTrigger", true)
            )

            val arr = obj.optJSONArray("nodes") ?: JSONArray()
            val migratedClickers = mutableListOf<OverlayNode>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val node = OverlayNode.fromJson(item)
                profile.nodes.add(node)

                // Migrate legacy tapSequence steps into real linked Clicker nodes
                val legacySeq = item.optJSONArray("tapSequence")
                if (node.isWatchZone && node.linkedClickers.isEmpty() && legacySeq != null && legacySeq.length() > 0) {
                    for (s in 0 until legacySeq.length()) {
                        val stepObj = legacySeq.optJSONObject(s) ?: continue
                        val clicker = OverlayNode(
                            name = "Click ${migratedClickers.size + 1}",
                            kind = NodeKind.AUTO_CLICK,
                            colorHex = node.colorHex,
                            x = stepObj.optInt("x", node.x + 160),
                            y = stepObj.optInt("y", node.y),
                            doubleTap = stepObj.optBoolean("doubleTap", false),
                            autoRepeatOnTimer = false
                        )
                        migratedClickers.add(clicker)
                        node.linkedClickers.add(
                            LinkedClicker(
                                clickerId = clicker.id,
                                delayBeforeMs = stepObj.optInt("delayBeforeMs", if (s == 0) 0 else 180)
                            )
                        )
                    }
                }
            }
            profile.nodes.addAll(migratedClickers)
            profile.pruneBrokenLinks()
            return profile
        }
    }
}
