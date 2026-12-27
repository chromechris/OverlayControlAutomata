package com.overlaycontrol.app.data

import android.content.Context
import com.overlaycontrol.app.model.AppProfile
import com.overlaycontrol.app.model.OverlayNode
import com.overlaycontrol.app.model.SavedSetup
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Shared in-memory + SharedPreferences JSON persistence for active profile AND named saved setups.
 */
object ProfileStore {
    private const val PREFS_NAME = "overlay_control_prefs"
    private const val KEY_PROFILE_JSON = "profile_json"
    private const val KEY_SAVED_SETUPS_JSON = "saved_setups_json"

    interface Listener {
        fun onProfileChanged()
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    @Volatile
    private var cachedProfile: AppProfile? = null

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    @Synchronized
    fun get(context: Context): AppProfile {
        cachedProfile?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PROFILE_JSON, null)
        val loaded = if (raw.isNullOrBlank()) {
            AppProfile()
        } else {
            runCatching { AppProfile.fromJsonString(raw) }.getOrElse { AppProfile() }
        }
        loaded.pruneBrokenLinks()
        cachedProfile = loaded
        return loaded
    }

    @Synchronized
    fun save(context: Context, notify: Boolean = true) {
        val profile = cachedProfile ?: return
        profile.pruneBrokenLinks()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_PROFILE_JSON, profile.toJsonString()).apply()
        if (notify) notifyListeners()
    }

    @Synchronized
    fun replaceProfile(context: Context, profile: AppProfile) {
        profile.pruneBrokenLinks()
        cachedProfile = profile
        save(context, notify = true)
    }

    // --- Named Saved Setups (in-app presets!) ---

    @Synchronized
    fun getSavedSetups(context: Context): MutableList<SavedSetup> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SAVED_SETUPS_JSON, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<SavedSetup>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val setup = SavedSetup.fromJson(obj)
                if (setup.id.isNotBlank() && setup.profileJson.isNotBlank()) list.add(setup)
            }
            list
        }.getOrElse { mutableListOf() }
    }

    @Synchronized
    fun saveCurrentSetup(context: Context, name: String): SavedSetup {
        val profile = get(context)
        val cleanName = name.trim().ifEmpty { "Setup ${getSavedSetups(context).size + 1}" }
        val setups = getSavedSetups(context)
        val existingIdx = setups.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }
        val entry = SavedSetup(
            id = if (existingIdx >= 0) setups[existingIdx].id else UUID.randomUUID().toString(),
            name = cleanName,
            savedAtMs = System.currentTimeMillis(),
            watcherCount = profile.watchers.size,
            clickerCount = profile.clickers.size,
            profileJson = profile.toJsonString()
        )
        if (existingIdx >= 0) setups[existingIdx] = entry
        else setups.add(0, entry)
        persistSetups(context, setups)
        return entry
    }

    @Synchronized
    fun loadSetup(context: Context, setupId: String): SavedSetup? {
        val setup = getSavedSetups(context).firstOrNull { it.id == setupId } ?: return null
        val loaded = runCatching { AppProfile.fromJsonString(setup.profileJson) }.getOrNull() ?: return null
        replaceProfile(context, loaded)
        return setup
    }

    @Synchronized
    fun deleteSetup(context: Context, setupId: String) {
        val setups = getSavedSetups(context)
        setups.removeAll { it.id == setupId }
        persistSetups(context, setups)
    }

    private fun persistSetups(context: Context, setups: List<SavedSetup>) {
        val arr = JSONArray()
        setups.forEach { arr.put(it.toJson()) }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SAVED_SETUPS_JSON, arr.toString()).apply()
        notifyListeners()
    }

    @Synchronized
    fun nextWatcherNumber(context: Context): Int = get(context).watchers.size + 1

    @Synchronized
    fun nextClickerNumber(context: Context): Int = get(context).clickers.size + 1

    @Synchronized
    fun addNode(context: Context, node: OverlayNode) {
        val profile = get(context)
        profile.nodes.add(node)
        save(context, notify = true)
    }

    @Synchronized
    fun removeNode(context: Context, nodeId: String) {
        val profile = get(context)
        profile.nodes.removeAll { it.id == nodeId }
        profile.pruneBrokenLinks()
        save(context, notify = true)
    }

    fun findNode(context: Context, nodeId: String): OverlayNode? =
        get(context).nodes.firstOrNull { it.id == nodeId }

    fun watchersOf(context: Context, clickerId: String) =
        get(context).controllersOf(clickerId)

    fun notifyListeners() {
        listeners.forEach { it.onProfileChanged() }
    }
}
