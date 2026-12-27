package com.overlaycontrol.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.overlaycontrol.app.model.VisualExample
import com.overlaycontrol.app.model.VisualRule
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Local-only persistence for learned VisualRules and their cropped example PNGs.
 * Everything stays strictly inside app-private storage (filesDir/visual_rules/).
 */
object VisualRuleStore {
    private const val PREFS_NAME = "overlay_control_visual_prefs"
    private const val KEY_RULES_JSON = "visual_rules_json"
    private const val DIR_NAME = "visual_rules"
    private const val TEMP_CAPTURE_NAME = "last_teach_capture.png"

    interface Listener {
        fun onVisualRulesChanged()
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    private val thumbCache = LruCache<String, Bitmap>(24)

    @Volatile
    private var cachedRules: MutableList<VisualRule>? = null

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun notifyListeners() {
        listeners.forEach { it.onVisualRulesChanged() }
    }

    private fun rulesDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    fun tempCaptureFile(context: Context): File =
        File(context.applicationContext.cacheDir, TEMP_CAPTURE_NAME)

    fun ruleReferenceFile(context: Context, ruleId: String): File =
        File(rulesDir(context), "${ruleId}_ref.jpg")

    fun saveRuleReferenceScreenshot(context: Context, ruleId: String, bitmap: Bitmap): File {
        val file = ruleReferenceFile(context, ruleId)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
        }
        return file
    }

    fun saveTempCapture(context: Context, bitmap: Bitmap): File {
        val file = tempCaptureFile(context)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
        }
        return file
    }

    @Synchronized
    fun getAll(context: Context): MutableList<VisualRule> {
        cachedRules?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RULES_JSON, null)
        val list = if (raw.isNullOrBlank()) {
            mutableListOf()
        } else {
            runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<VisualRule>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    out.add(VisualRule.fromJson(obj))
                }
                out
            }.getOrElse { mutableListOf() }
        }
        cachedRules = list
        return list
    }

    fun find(context: Context, ruleId: String): VisualRule? =
        getAll(context).firstOrNull { it.id == ruleId }

    fun hasEnabledRules(context: Context): Boolean =
        getAll(context).any { it.enabled && it.positiveExamples.isNotEmpty() }

    @Synchronized
    fun save(context: Context, notify: Boolean = true) {
        val list = cachedRules ?: return
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_RULES_JSON, arr.toString()).apply()
        if (notify) notifyListeners()
    }

    @Synchronized
    fun upsert(context: Context, rule: VisualRule) {
        val list = getAll(context)
        val idx = list.indexOfFirst { it.id == rule.id }
        if (idx >= 0) list[idx] = rule else list.add(0, rule)
        save(context, notify = true)
    }

    @Synchronized
    fun delete(context: Context, ruleId: String) {
        val list = getAll(context)
        val rule = list.firstOrNull { it.id == ruleId } ?: return
        rule.positiveExamples.forEach { deleteExampleFile(context, it.fileName) }
        rule.negativeExamples.forEach { deleteExampleFile(context, it.fileName) }
        runCatching { ruleReferenceFile(context, ruleId).delete() }
        list.removeAll { it.id == ruleId }
        save(context, notify = true)
    }

    fun saveExampleCrop(
        context: Context,
        ruleId: String,
        crop: Bitmap,
        isPositive: Boolean
    ): VisualExample {
        val exId = UUID.randomUUID().toString()
        val tag = if (isPositive) "pos" else "neg"
        val fileName = "${ruleId}_${tag}_${exId.take(8)}.png"
        val file = File(rulesDir(context), fileName)
        FileOutputStream(file).use { out ->
            crop.compress(Bitmap.CompressFormat.PNG, 95, out)
        }
        return VisualExample(
            id = exId,
            fileName = fileName,
            width = crop.width,
            height = crop.height,
            isPositive = isPositive
        )
    }

    fun loadExampleBitmap(context: Context, fileName: String): Bitmap? {
        if (fileName.isBlank()) return null
        val file = File(rulesDir(context), fileName)
        if (!file.exists()) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    fun loadThumbnail(context: Context, fileName: String): Bitmap? {
        if (fileName.isBlank()) return null
        thumbCache.get(fileName)?.let { if (!it.isRecycled) return it }
        val bmp = loadExampleBitmap(context, fileName) ?: return null
        val maxSide = 140
        val out = if (bmp.width > maxSide || bmp.height > maxSide) {
            val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
            val scaled = Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (scaled !== bmp) bmp.recycle()
            scaled
        } else {
            bmp
        }
        thumbCache.put(fileName, out)
        return out
    }

    fun loadPositiveBitmaps(context: Context, rule: VisualRule): List<Bitmap> =
        rule.positiveExamples.mapNotNull { loadExampleBitmap(context, it.fileName) }

    fun loadNegativeBitmaps(context: Context, rule: VisualRule): List<Bitmap> =
        rule.negativeExamples.mapNotNull { loadExampleBitmap(context, it.fileName) }

    private fun deleteExampleFile(context: Context, fileName: String) {
        if (fileName.isBlank()) return
        thumbCache.remove(fileName)
        runCatching { File(rulesDir(context), fileName).delete() }
    }
}
