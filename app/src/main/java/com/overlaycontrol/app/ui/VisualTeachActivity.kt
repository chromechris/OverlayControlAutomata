package com.overlaycontrol.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.overlaycontrol.app.data.VisualRuleStore
import com.overlaycontrol.app.engine.ScreenUtils
import com.overlaycontrol.app.engine.VisualTemplateMatcher
import com.overlaycontrol.app.model.VisualActionType
import com.overlaycontrol.app.model.VisualMatchMode
import com.overlaycontrol.app.model.VisualRule
import com.overlaycontrol.app.model.VisualSearchScope
import com.overlaycontrol.app.service.OverlayControllerService
import com.overlaycontrol.app.ui.overlay.VisualAnnotatorView
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Interactive screenshot teaching studio for OverlayControlAutomata.
 *
 * Modes:
 *  - MODE_CREATE: Draw trigger box -> pick Tap / Double-Tap / Long-Press / Slide -> tune & save rule
 *  - MODE_EDIT: Edit an existing rule's action, matching style, search scope, confidence, and test it
 *  - MODE_ADD_POSITIVE: Add another visual state screenshot example (teaches tolerance to state changes!)
 *  - MODE_ADD_NEGATIVE: Mark a false-match region as "Not This" so the matcher ignores it
 */
class VisualTeachActivity : AppCompatActivity() {

    private lateinit var annotator: VisualAnnotatorView
    private lateinit var bottomPanel: LinearLayout
    private lateinit var stepBody: LinearLayout
    private lateinit var statusLine: TextView

    private var teachMode: String = MODE_CREATE
    private var editingRule: VisualRule? = null
    private var screenshotBitmap: Bitmap? = null

    private var activeStep: Int = 0 // 0 = Box, 1 = Response, 2 = Tune & Save
    private val stepButtons = mutableListOf<TextView>()

    // Draft rule fields
    private var ruleName: String = "Visual Action"
    private var actionType: VisualActionType = VisualActionType.TAP
    private var relativeToMatch: Boolean = true
    private var actionDurationMs: Int = 320
    private var matchMode: VisualMatchMode = VisualMatchMode.SHAPE_AND_COLOR
    private var searchScope: VisualSearchScope = VisualSearchScope.LOCAL
    private var searchMarginPx: Int = 160
    private var confidenceThreshold: Float = 0.72f
    private var allowScaleTolerance: Boolean = false
    private var confirmFrames: Int = 2
    private var cooldownMs: Int = 1200

    private var edgePreviewEnabled = false
    private var userCustomizedActionPoint = false
    private var boxModifiedInEdit = false
    private var isCropOnlyFallback = false
    @Volatile
    private var activityDestroyed = false

    private val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        teachMode = intent.getStringExtra(EXTRA_TEACH_MODE) ?: MODE_CREATE
        isCropOnlyFallback = intent.getBooleanExtra(EXTRA_IS_CROP_ONLY, false)
        val ruleId = intent.getStringExtra(EXTRA_RULE_ID)
        editingRule = ruleId?.let { VisualRuleStore.find(this, it) }

        screenshotBitmap = loadInputScreenshot()
        if (screenshotBitmap == null) {
            Toast.makeText(this, "Could not load screenshot image.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        editingRule?.let { loadDraftFromRule(it) } ?: run {
            val nextNum = VisualRuleStore.getAll(this).size + 1
            ruleName = "Smart Action $nextNum"
        }

        buildUi()
        initAnnotatorGeometry()
        if (teachMode == MODE_ADD_POSITIVE || teachMode == MODE_ADD_NEGATIVE) {
            annotator.editTool = VisualAnnotatorView.EditTool.BOX
            annotator.isNegativeBoxMode = (teachMode == MODE_ADD_NEGATIVE)
            renderAddExampleControls()
        } else {
            selectStep(0)
        }
    }

    private fun loadInputScreenshot(): Bitmap? {
        val path = intent.getStringExtra(EXTRA_IMAGE_PATH)
        if (!path.isNullOrBlank()) {
            val f = File(path)
            if (f.exists()) {
                return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
            }
        }
        val uriStr = intent.getStringExtra(EXTRA_IMAGE_URI)
        if (!uriStr.isNullOrBlank()) {
            return runCatching {
                val uri = Uri.parse(uriStr)
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
        }
        val temp = VisualRuleStore.tempCaptureFile(this)
        if (temp.exists()) {
            return runCatching { BitmapFactory.decodeFile(temp.absolutePath) }.getOrNull()
        }
        return null
    }

    private fun loadDraftFromRule(rule: VisualRule) {
        ruleName = rule.name
        actionType = rule.actionType
        relativeToMatch = rule.relativeToMatch
        actionDurationMs = rule.actionDurationMs
        matchMode = rule.matchMode
        searchScope = rule.searchScope
        searchMarginPx = rule.searchMarginPx
        confidenceThreshold = rule.confidenceThreshold
        allowScaleTolerance = rule.allowScaleTolerance
        confirmFrames = rule.confirmFrames
        cooldownMs = rule.cooldownMs
        userCustomizedActionPoint = true
    }

    private fun initAnnotatorGeometry() {
        val bmp = screenshotBitmap ?: return
        annotator.screenshot = bmp
        val rule = editingRule
        if (rule != null && teachMode != MODE_ADD_NEGATIVE && !isCropOnlyFallback) {
            val sx = bmp.width.toFloat() / rule.refScreenW.coerceAtLeast(1)
            val sy = bmp.height.toFloat() / rule.refScreenH.coerceAtLeast(1)
            val l = (rule.regionX * sx).coerceIn(0f, max(0f, bmp.width - 48f))
            val t = (rule.regionY * sy).coerceIn(0f, max(0f, bmp.height - 48f))
            val r = (l + rule.regionW * sx).coerceIn(l + 48f, bmp.width.toFloat())
            val b = (t + rule.regionH * sy).coerceIn(t + 48f, bmp.height.toFloat())
            annotator.triggerRect.set(l, t, r, b)

            val cx = annotator.triggerRect.centerX()
            val cy = annotator.triggerRect.centerY()
            if (rule.relativeToMatch) {
                annotator.tapPoint.set(cx + rule.tapOffsetX * sx, cy + rule.tapOffsetY * sy)
                annotator.slideStart.set(cx + rule.slideStartOffsetX * sx, cy + rule.slideStartOffsetY * sy)
                annotator.slideEnd.set(cx + rule.slideEndOffsetX * sx, cy + rule.slideEndOffsetY * sy)
            } else {
                annotator.tapPoint.set(rule.tapOffsetX * sx, rule.tapOffsetY * sy)
                annotator.slideStart.set(rule.slideStartOffsetX * sx, rule.slideStartOffsetY * sy)
                annotator.slideEnd.set(rule.slideEndOffsetX * sx, rule.slideEndOffsetY * sy)
            }
        } else if (rule != null && isCropOnlyFallback) {
            // Legacy fallback when only the button crop exists: fit full crop
            annotator.triggerRect.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
            annotator.centerTapOnBox()
            annotator.centerSlideOnBox()
        } else {
            val bw = bmp.width.toFloat()
            val bh = bmp.height.toFloat()
            annotator.triggerRect.set(bw * 0.28f, bh * 0.42f, bw * 0.72f, bh * 0.54f)
            annotator.centerTapOnBox()
            annotator.centerSlideOnBox()
        }
        annotator.searchMarginPx = searchMarginPx
        annotator.onBoxChanged = {
            if (teachMode == MODE_EDIT) boxModifiedInEdit = true
            if (!userCustomizedActionPoint) {
                annotator.centerTapOnBox()
                annotator.centerSlideOnBox()
            }
            refreshEdgePreviewAsync()
            updateStatusHint()
        }
        annotator.onActionGeometryChanged = {
            userCustomizedActionPoint = true
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F14"))
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(8f))
            setBackgroundColor(Color.parseColor("#111827"))
        }
        val titleText = when (teachMode) {
            MODE_ADD_POSITIVE -> "Add State Example"
            MODE_ADD_NEGATIVE -> "Mark 'Not This'"
            MODE_EDIT -> "Edit Visual Action"
            else -> "Teach From Screenshot"
        }
        topBar.addView(TextView(this).apply {
            text = titleText
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 15.5f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(makeChip("Close", "#1F2937", "#374151") { finish() })
        root.addView(topBar)

        // Step Tabs (only for Create/Edit)
        if (teachMode == MODE_CREATE || teachMode == MODE_EDIT) {
            val tabs = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
                setBackgroundColor(Color.parseColor("#0F172A"))
            }
            val labels = listOf("1. Trigger Box", "2. Action", "3. Learn & Save")
            labels.forEachIndexed { idx, label ->
                val btn = TextView(this).apply {
                    text = label
                    textSize = 12f
                    paint.isFakeBoldText = true
                    gravity = Gravity.CENTER
                    setPadding(dp(8f), dp(7f), dp(8f), dp(7f))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < labels.lastIndex) marginEnd = dp(6f)
                    }
                    setOnClickListener { selectStep(idx) }
                }
                stepButtons.add(btn)
                tabs.addView(btn)
            }
            root.addView(tabs)
        }

        // Screenshot Annotator Canvas (gets most of the screen!)
        val canvasHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        annotator = VisualAnnotatorView(this)
        canvasHost.addView(
            annotator,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        statusLine = TextView(this).apply {
            text = "Drag around the button to box it"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 11.5f
            paint.isFakeBoldText = true
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = roundBg("#DD0D1117", "#334155", 10f)
        }
        canvasHost.addView(
            statusLine,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(8f) }
        )
        root.addView(canvasHost)

        // Bottom Controls Drawer
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(10f), dp(14f), dp(14f))
        }
        stepBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bottomPanel.addView(stepBody)
        scroll.addView(bottomPanel)
        root.addView(scroll)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
    }

    private fun selectStep(step: Int) {
        activeStep = step
        stepButtons.forEachIndexed { idx, btn ->
            val active = idx == step
            btn.setTextColor(Color.parseColor(if (active) "#0B0F14" else "#94A3B8"))
            btn.background = roundBg(
                if (active) "#22D3EE" else "#1E293B",
                if (active) "#22D3EE" else "#334155",
                8f
            )
        }

        annotator.showSearchMargin = (step == 0 && searchScope == VisualSearchScope.LOCAL)
        annotator.editTool = when (step) {
            1 -> if (actionType == VisualActionType.SLIDE) VisualAnnotatorView.EditTool.SLIDE_ARROW
                 else VisualAnnotatorView.EditTool.TAP_TARGET
            else -> VisualAnnotatorView.EditTool.BOX
        }
        updateStatusHint()
        renderStepPanel()
    }

    private fun updateStatusHint() {
        statusLine.text = when {
            teachMode == MODE_ADD_NEGATIVE -> "Box the part that should NOT trigger"
            teachMode == MODE_ADD_POSITIVE -> "Box the same button in its new state"
            activeStep == 0 -> "Drag to box trigger • Drag corners to resize (${annotator.triggerRect.width().toInt()}×${annotator.triggerRect.height().toInt()}px)"
            activeStep == 1 && actionType == VisualActionType.SLIDE -> "Drag green START → red END arrow to teach the slide"
            activeStep == 1 -> "Tap or drag crosshair to set where to ${actionType.label.lowercase()}"
            else -> "Ready to learn & save!"
        }
    }

    private fun renderStepPanel() {
        stepBody.removeAllViews()
        when (activeStep) {
            0 -> renderTriggerStep()
            1 -> renderActionStep()
            2 -> renderLearnStep()
        }
    }

    private fun renderTriggerStep() {
        stepBody.addView(TextView(this).apply {
            text = "Box the button/icon/region loosely — edges and shape matter more than exact background."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            setPadding(0, 0, 0, dp(8f))
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(makeChip(
            if (edgePreviewEnabled) "Edge Focus: ON" else "Edge Focus: OFF",
            if (edgePreviewEnabled) "#14532D" else "#1F2937",
            if (edgePreviewEnabled) "#22C55E" else "#374151"
        ) {
            edgePreviewEnabled = !edgePreviewEnabled
            annotator.showEdgePreview = edgePreviewEnabled
            if (edgePreviewEnabled) refreshEdgePreviewAsync()
            renderStepPanel()
        })
        row.addView(makeSpacer(6f))
        row.addView(makeChip("Test Match", "#155E75", "#22D3EE") { runTestMatchAsync() })
        row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        row.addView(makePrimaryButton("Next: Action →", "#166534", "#22C55E") { selectStep(1) })
        stepBody.addView(row)
    }

    private fun renderActionStep() {
        val typesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8f))
        }
        VisualActionType.entries.forEachIndexed { idx, t ->
            val selected = t == actionType
            val chip = TextView(this).apply {
                text = t.badge
                textSize = 11.5f
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(if (selected) "#0B0F14" else "#CBD5E1"))
                setPadding(dp(8f), dp(7f), dp(8f), dp(7f))
                background = roundBg(
                    if (selected) "#22C55E" else "#1F2937",
                    if (selected) "#22C55E" else "#374151",
                    8f
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < VisualActionType.entries.lastIndex) marginEnd = dp(5f)
                }
                setOnClickListener {
                    actionType = t
                    if (t == VisualActionType.LONG_PRESS && actionDurationMs < 400) actionDurationMs = 650
                    if (t == VisualActionType.SLIDE && actionDurationMs > 1200) actionDurationMs = 320
                    selectStep(1)
                }
            }
            typesRow.addView(chip)
        }
        stepBody.addView(typesRow)

        val relCheck = CheckBox(this).apply {
            text = "Follow button if it moves (relative to matched box)"
            isChecked = relativeToMatch
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12f
            setOnCheckedChangeListener { _, checked -> relativeToMatch = checked }
        }
        stepBody.addView(relCheck)

        if (actionType == VisualActionType.LONG_PRESS || actionType == VisualActionType.SLIDE) {
            val durLabel = TextView(this).apply {
                text = "${if (actionType == VisualActionType.SLIDE) "Slide" else "Hold"} duration: ${actionDurationMs} ms"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11.5f
            }
            stepBody.addView(durLabel)
            stepBody.addView(SeekBar(this).apply {
                max = 1800
                progress = (actionDurationMs - 100).coerceIn(0, 1800)
                setOnSeekBarChangeListener(simpleSeek { p ->
                    actionDurationMs = 100 + p
                    durLabel.text = "${if (actionType == VisualActionType.SLIDE) "Slide" else "Hold"} duration: ${actionDurationMs} ms"
                })
            })
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, 0)
        }
        btnRow.addView(makeChip("Center on Box", "#1F2937", "#374151") {
            if (actionType == VisualActionType.SLIDE) annotator.centerSlideOnBox() else annotator.centerTapOnBox()
        })
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        btnRow.addView(makeChip("← Back", "#1F2937", "#374151") { selectStep(0) })
        btnRow.addView(makeSpacer(6f))
        btnRow.addView(makePrimaryButton("Next: Save →", "#166534", "#22C55E") { selectStep(2) })
        stepBody.addView(btnRow)
    }

    private fun renderLearnStep() {
        val nameInput = EditText(this).apply {
            setText(ruleName)
            hint = "Rule name (e.g. Skip Ad, Claim Reward)"
            setTextColor(Color.parseColor("#E6EDF3"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = roundBg("#1E293B", "#334155", 8f)
            setOnFocusChangeListener { _, _ -> ruleName = text.toString().trim().ifEmpty { ruleName } }
        }
        stepBody.addView(nameInput, matchWidth(6))

        // Match Mode Row
        stepBody.addView(sectionLabel("MATCH STYLE (HOW TO RECOGNIZE VARIATIONS)"))
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val modeHint = TextView(this).apply {
            text = matchMode.hint
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(0, dp(2f), 0, dp(6f))
        }
        VisualMatchMode.entries.forEachIndexed { idx, m ->
            val sel = m == matchMode
            modeRow.addView(TextView(this).apply {
                text = m.label
                textSize = 11f
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(if (sel) "#0B0F14" else "#CBD5E1"))
                setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
                background = roundBg(
                    if (sel) "#22D3EE" else "#1F2937",
                    if (sel) "#22D3EE" else "#374151",
                    8f
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < VisualMatchMode.entries.lastIndex) marginEnd = dp(5f)
                }
                setOnClickListener {
                    matchMode = m
                    renderStepPanel()
                }
            })
        }
        stepBody.addView(modeRow)
        stepBody.addView(modeHint)

        // Search Scope Row
        stepBody.addView(sectionLabel("SEARCH AREA"))
        val scopeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        VisualSearchScope.entries.forEachIndexed { idx, s ->
            val sel = s == searchScope
            scopeRow.addView(TextView(this).apply {
                text = s.label
                textSize = 11.5f
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(if (sel) "#0B0F14" else "#CBD5E1"))
                setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
                background = roundBg(
                    if (sel) "#A78BFA" else "#1F2937",
                    if (sel) "#A78BFA" else "#374151",
                    8f
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < VisualSearchScope.entries.lastIndex) marginEnd = dp(6f)
                }
                setOnClickListener {
                    searchScope = s
                    annotator.showSearchMargin = (s == VisualSearchScope.LOCAL)
                    renderStepPanel()
                }
            })
        }
        stepBody.addView(scopeRow, matchWidth(6))

        // Confidence Slider
        val confPct = (confidenceThreshold * 100f).toInt()
        val confLabel = TextView(this).apply {
            text = "Match Confidence: $confPct%  (${describeConfidence(confPct)})"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
        }
        stepBody.addView(confLabel)
        stepBody.addView(SeekBar(this).apply {
            max = 46 // 48..94
            progress = (confPct - 48).coerceIn(0, 46)
            setOnSeekBarChangeListener(simpleSeek { p ->
                val v = 48 + p
                confidenceThreshold = v / 100f
                confLabel.text = "Match Confidence: $v%  (${describeConfidence(v)})"
            })
        })

        // Cooldown Slider
        val cdLabel = TextView(this).apply {
            text = "Cooldown: ${cooldownMs} ms"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            setPadding(0, dp(4f), 0, 0)
        }
        stepBody.addView(cdLabel)
        stepBody.addView(SeekBar(this).apply {
            max = 4800 // 200..5000ms
            progress = (cooldownMs - 200).coerceIn(0, 4800)
            setOnSeekBarChangeListener(simpleSeek { p ->
                cooldownMs = 200 + p
                cdLabel.text = "Cooldown: ${cooldownMs} ms"
            })
        })

        // Confirm frames selector
        val confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(2f))
        }
        confirmRow.addView(TextView(this).apply {
            text = "Confirm frames: "
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
        })
        listOf(1, 2, 3).forEach { frames ->
            val sel = confirmFrames == frames
            confirmRow.addView(TextView(this).apply {
                text = "$frames"
                textSize = 11.5f
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(if (sel) "#0B0F14" else "#CBD5E1"))
                setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
                background = roundBg(
                    if (sel) "#22D3EE" else "#1F2937",
                    if (sel) "#22D3EE" else "#374151",
                    7f
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6f) }
                setOnClickListener {
                    confirmFrames = frames
                    ruleName = nameInput.text.toString().trim().ifEmpty { ruleName }
                    renderStepPanel()
                }
            })
        }
        stepBody.addView(confirmRow)

        val scaleCheck = CheckBox(this).apply {
            text = "Flexible size (also checks 90% and 110% scale)"
            isChecked = allowScaleTolerance
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            setOnCheckedChangeListener { _, checked -> allowScaleTolerance = checked }
        }
        stepBody.addView(scaleCheck)

        // Save / Test buttons
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, 0)
        }
        footer.addView(makeChip("Test Match", "#155E75", "#22D3EE") {
            ruleName = nameInput.text.toString().trim().ifEmpty { ruleName }
            runTestMatchAsync()
        })
        footer.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        footer.addView(makeChip("← Back", "#1F2937", "#374151") {
            ruleName = nameInput.text.toString().trim().ifEmpty { ruleName }
            selectStep(1)
        })
        footer.addView(makeSpacer(6f))
        footer.addView(makePrimaryButton(if (teachMode == MODE_EDIT) "Save Changes" else "Save Rule", "#166534", "#22C55E") {
            ruleName = nameInput.text.toString().trim().ifEmpty { "Visual Action" }
            saveRuleAndFinish()
        })
        stepBody.addView(footer)
    }

    private fun renderAddExampleControls() {
        stepBody.removeAllViews()
        val isNeg = teachMode == MODE_ADD_NEGATIVE
        val rule = editingRule
        stepBody.addView(TextView(this).apply {
            text = if (isNeg) {
                "Box the look-alike area that caused a false match on '${rule?.name ?: "this rule"}'. The model will learn to ignore it."
            } else {
                "Box '${rule?.name ?: "this button"}' in its new visual state. Multiple examples teach the app which pixels stay consistent and which can change!"
            }
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding(0, 0, 0, dp(10f))
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(makeChip(
            if (edgePreviewEnabled) "Edge Focus: ON" else "Edge Focus: OFF",
            if (edgePreviewEnabled) "#14532D" else "#1F2937",
            if (edgePreviewEnabled) "#22C55E" else "#374151"
        ) {
            edgePreviewEnabled = !edgePreviewEnabled
            annotator.showEdgePreview = edgePreviewEnabled
            if (edgePreviewEnabled) refreshEdgePreviewAsync()
            renderAddExampleControls()
        })
        row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        row.addView(makePrimaryButton(
            if (isNeg) "Save 'Not This'" else "Add State Example",
            if (isNeg) "#7F1D1D" else "#166534",
            if (isNeg) "#EF4444" else "#22C55E"
        ) {
            saveExampleAndFinish(isPositive = !isNeg)
        })
        stepBody.addView(row)
        updateStatusHint()
    }

    private fun cropTriggerFromScreenshot(): Bitmap? {
        val bmp = screenshotBitmap ?: return null
        val r = annotator.triggerRect
        val x = r.left.toInt().coerceIn(0, bmp.width - 1)
        val y = r.top.toInt().coerceIn(0, bmp.height - 1)
        val w = r.width().toInt().coerceAtLeast(16).coerceAtMost(bmp.width - x)
        val h = r.height().toInt().coerceAtLeast(16).coerceAtMost(bmp.height - y)
        return Bitmap.createBitmap(bmp, x, y, w, h)
    }

    private fun refreshEdgePreviewAsync() {
        if (!edgePreviewEnabled) return
        val crop = cropTriggerFromScreenshot() ?: return
        val existingPos = editingRule?.let { VisualRuleStore.loadPositiveBitmaps(this, it) } ?: emptyList()
        thread {
            val allPos = if (teachMode == MODE_ADD_POSITIVE) existingPos + crop else existingPos
            val edgeBmp = VisualTemplateMatcher.buildEdgePreviewBitmap(crop, allPos)
            existingPos.forEach { it.recycle() }
            crop.recycle()
            if (activityDestroyed) {
                edgeBmp.recycle()
                return@thread
            }
            runOnUiThread {
                if (!activityDestroyed) annotator.edgePreviewBitmap = edgeBmp
            }
        }
    }

    private fun runTestMatchAsync() {
        val srcBmp = screenshotBitmap ?: return
        val bmpCopy = srcBmp.copy(Bitmap.Config.ARGB_8888, false) ?: return
        val draftRule = buildDraftRuleObject(preserveId = true)
        val crop = cropTriggerFromScreenshot() ?: run {
            bmpCopy.recycle()
            return
        }
        statusLine.text = "Testing match on screenshot..."
        thread {
            val pos = if (teachMode == MODE_EDIT && editingRule != null && !boxModifiedInEdit) {
                VisualRuleStore.loadPositiveBitmaps(this, editingRule!!).ifEmpty { listOf(crop) }
            } else listOf(crop)
            val neg = if (editingRule != null) VisualRuleStore.loadNegativeBitmaps(this, editingRule!!) else emptyList()
            val model = VisualTemplateMatcher.compile(draftRule, pos, neg)
            val res = model?.let { VisualTemplateMatcher.findBestMatch(it, draftRule, bmpCopy) }
            pos.forEach { if (it !== crop) it.recycle() }
            neg.forEach { it.recycle() }
            crop.recycle()
            bmpCopy.recycle()
            if (activityDestroyed) return@thread
            runOnUiThread {
                if (activityDestroyed) return@runOnUiThread
                annotator.testMatchResult = res
                statusLine.text = if (res == null) {
                    "Could not test match."
                } else {
                    val pct = (res.score * 100).toInt()
                    when {
                        res.rejectedByNegative -> "Rejected by negative example ($pct%)"
                        res.found -> "✓ Matched at $pct% (threshold ${(draftRule.confidenceThreshold * 100).toInt()}%)"
                        else -> "Best score $pct% (below ${(draftRule.confidenceThreshold * 100).toInt()}%)"
                    }
                }
            }
        }
    }

    private fun buildDraftRuleObject(preserveId: Boolean): VisualRule {
        val bmp = screenshotBitmap!!
        val r = annotator.triggerRect
        val cx = r.centerX()
        val cy = r.centerY()
        val existing = if (preserveId) editingRule else null
        return VisualRule(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = ruleName,
            enabled = existing?.enabled ?: true,
            regionX = r.left.toInt(),
            regionY = r.top.toInt(),
            regionW = r.width().toInt().coerceAtLeast(24),
            regionH = r.height().toInt().coerceAtLeast(24),
            refScreenW = bmp.width,
            refScreenH = bmp.height,
            actionType = actionType,
            relativeToMatch = relativeToMatch,
            tapOffsetX = (if (relativeToMatch) annotator.tapPoint.x - cx else annotator.tapPoint.x).toInt(),
            tapOffsetY = (if (relativeToMatch) annotator.tapPoint.y - cy else annotator.tapPoint.y).toInt(),
            slideStartOffsetX = (if (relativeToMatch) annotator.slideStart.x - cx else annotator.slideStart.x).toInt(),
            slideStartOffsetY = (if (relativeToMatch) annotator.slideStart.y - cy else annotator.slideStart.y).toInt(),
            slideEndOffsetX = (if (relativeToMatch) annotator.slideEnd.x - cx else annotator.slideEnd.x).toInt(),
            slideEndOffsetY = (if (relativeToMatch) annotator.slideEnd.y - cy else annotator.slideEnd.y).toInt(),
            actionDurationMs = actionDurationMs,
            matchMode = matchMode,
            searchScope = searchScope,
            searchMarginPx = searchMarginPx,
            confidenceThreshold = confidenceThreshold,
            allowScaleTolerance = allowScaleTolerance,
            confirmFrames = confirmFrames,
            cooldownMs = cooldownMs,
            pollIntervalMs = existing?.pollIntervalMs ?: 240,
            maxTriggers = existing?.maxTriggers ?: 0,
            positiveExamples = existing?.positiveExamples?.toMutableList() ?: mutableListOf(),
            negativeExamples = existing?.negativeExamples?.toMutableList() ?: mutableListOf()
        )
    }

    private fun saveRuleAndFinish() {
        val crop = cropTriggerFromScreenshot() ?: return
        val rule = buildDraftRuleObject(preserveId = (teachMode == MODE_EDIT))
        if (teachMode == MODE_CREATE || rule.positiveExamples.isEmpty()) {
            val ex = VisualRuleStore.saveExampleCrop(this, rule.id, crop, isPositive = true)
            rule.positiveExamples.add(ex)
            screenshotBitmap?.let { VisualRuleStore.saveRuleReferenceScreenshot(this, rule.id, it) }
        } else if (teachMode == MODE_EDIT && boxModifiedInEdit && !isCropOnlyFallback) {
            // User resized/moved the box in Edit mode — update the primary positive example crop too!
            val updated = VisualRuleStore.saveExampleCrop(this, rule.id, crop, isPositive = true)
            rule.positiveExamples[0] = updated
        }
        if (isCropOnlyFallback && editingRule != null) {
            // Preserve original screen geometry when editing a crop-only fallback
            rule.regionX = editingRule!!.regionX
            rule.regionY = editingRule!!.regionY
            rule.regionW = editingRule!!.regionW
            rule.regionH = editingRule!!.regionH
            rule.refScreenW = editingRule!!.refScreenW
            rule.refScreenH = editingRule!!.refScreenH
        }
        crop.recycle()
        VisualRuleStore.upsert(this, rule)
        OverlayControllerService.instance?.invalidateVisualRule(rule.id)
        Toast.makeText(
            this,
            "Learned '${rule.name}' (${rule.positiveExamples.size} state(s))!",
            Toast.LENGTH_SHORT
        ).show()
        finish()
    }

    private fun saveExampleAndFinish(isPositive: Boolean) {
        val rule = editingRule ?: return
        val crop = cropTriggerFromScreenshot() ?: return
        val ex = VisualRuleStore.saveExampleCrop(this, rule.id, crop, isPositive = isPositive)
        crop.recycle()
        if (isPositive) {
            rule.positiveExamples.add(ex)
            Toast.makeText(
                this,
                "Added state #${rule.positiveExamples.size} for '${rule.name}' — stability updated!",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            rule.negativeExamples.add(ex)
            Toast.makeText(
                this,
                "Added 'Not This' #${rule.negativeExamples.size} for '${rule.name}'.",
                Toast.LENGTH_SHORT
            ).show()
        }
        VisualRuleStore.save(this, notify = true)
        OverlayControllerService.instance?.invalidateVisualRule(rule.id)
        finish()
    }

    private fun describeConfidence(pct: Int): String = when {
        pct <= 60 -> "Loose — catches big changes"
        pct <= 75 -> "Balanced — handles app states"
        pct <= 85 -> "Firm — similar appearance"
        else -> "Very strict"
    }

    private fun sectionLabel(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#8B949E"))
        textSize = 10f
        paint.isFakeBoldText = true
        letterSpacing = 0.06f
        setPadding(0, dp(4f), 0, dp(4f))
    }

    private fun makeChip(label: String, bgHex: String, borderHex: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 11.5f
            paint.isFakeBoldText = true
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            background = roundBg(bgHex, borderHex, 8f)
            setOnClickListener { onClick() }
        }

    private fun makePrimaryButton(label: String, bgHex: String, borderHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#F0FDF4"))
            textSize = 12f
            paint.isFakeBoldText = true
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = roundBg(bgHex, borderHex, 8f)
            setOnClickListener { onClick() }
        }

    private fun makeSpacer(widthDp: Float) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    private fun matchWidth(bottomMarginDp: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(bottomMarginDp.toFloat()) }

    private fun roundBg(fillHex: String, strokeHex: String, radiusDp: Float) = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1f), Color.parseColor(strokeHex))
    }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    override fun onDestroy() {
        activityDestroyed = true
        screenshotBitmap = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TEACH_MODE = "teach_mode"
        const val EXTRA_RULE_ID = "rule_id"
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_IMAGE_URI = "image_uri"
        const val EXTRA_IS_CROP_ONLY = "is_crop_only"

        const val MODE_CREATE = "create"
        const val MODE_EDIT = "edit"
        const val MODE_ADD_POSITIVE = "add_positive"
        const val MODE_ADD_NEGATIVE = "add_negative"
    }
}
