package com.overlaycontrol.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.overlaycontrol.app.R
import com.overlaycontrol.app.data.ProfileStore
import com.overlaycontrol.app.data.VisualRuleStore
import com.overlaycontrol.app.engine.ScreenUtils
import com.overlaycontrol.app.model.AppProfile
import com.overlaycontrol.app.model.NodeKind
import com.overlaycontrol.app.model.OverlayNode
import com.overlaycontrol.app.model.VisualRule
import com.overlaycontrol.app.service.AutoClickAccessibilityService
import com.overlaycontrol.app.service.OverlayControllerService

class MainActivity : AppCompatActivity(), ProfileStore.Listener, VisualRuleStore.Listener {

    private lateinit var overlayBadge: TextView
    private lateinit var accessBadge: TextView
    private lateinit var notifBadge: TextView
    private lateinit var launchButton: Button
    private lateinit var visualRulesContainer: LinearLayout
    private lateinit var visualCountLabel: TextView
    private lateinit var watchersContainer: LinearLayout
    private lateinit var clickersContainer: LinearLayout
    private lateinit var savedSetupsContainer: LinearLayout
    private lateinit var watcherCountLabel: TextView
    private lateinit var clickerCountLabel: TextView

    private var pendingTeachMode: String = VisualTeachActivity.MODE_CREATE
    private var pendingTeachRuleId: String? = null
    private var isResumedState: Boolean = false

    private val requestNotifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshStatus() }

    private val exportProfileLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) exportProfileToUri(uri)
        }

    private val importProfileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importProfileFromUri(uri)
        }

    private val pickScreenshotLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                val intent = Intent(this, VisualTeachActivity::class.java).apply {
                    putExtra(VisualTeachActivity.EXTRA_IMAGE_URI, uri.toString())
                    putExtra(VisualTeachActivity.EXTRA_TEACH_MODE, pendingTeachMode)
                    pendingTeachRuleId?.let { putExtra(VisualTeachActivity.EXTRA_RULE_ID, it) }
                }
                startActivity(intent)
            }
        }

    private val accessibilityListener: (Boolean) -> Unit = {
        runOnUiThread { refreshStatus() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(buildUi())

        ProfileStore.addListener(this)
        VisualRuleStore.addListener(this)
        AutoClickAccessibilityService.addStateListener(accessibilityListener)
    }

    override fun onResume() {
        super.onResume()
        isResumedState = true
        refreshStatus()
        refreshLists()
        refreshVisualRulesList()
    }

    override fun onPause() {
        isResumedState = false
        super.onPause()
    }

    override fun onDestroy() {
        ProfileStore.removeListener(this)
        VisualRuleStore.removeListener(this)
        AutoClickAccessibilityService.removeStateListener(accessibilityListener)
        super.onDestroy()
    }

    override fun onProfileChanged() {
        runOnUiThread { refreshLists() }
    }

    override fun onVisualRulesChanged() {
        if (!isResumedState) return
        runOnUiThread {
            if (isResumedState) refreshVisualRulesList()
        }
    }

    private fun dp(value: Float): Int = ScreenUtils.dpToPx(this, value)

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D1117"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(18f), dp(16f), dp(28f))
        }
        scroll.addView(root)

        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // Header
        root.addView(TextView(this).apply {
            text = "OverlayControlAutomata"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 24f
            paint.isFakeBoldText = true
        })
        root.addView(TextView(this).apply {
            text = "1. Place Watcher  →  2. Link Clickers  →  3. Start"
            setTextColor(Color.parseColor("#22D3EE"))
            textSize = 12.5f
            paint.isFakeBoldText = true
            setPadding(0, dp(3f), 0, dp(14f))
        })

        // Primary Launch + Demo Row
        val ctaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWidth(bottomMargin = 14)
        }
        launchButton = Button(this).apply {
            text = "START OVERLAY"
            isAllCaps = false
            textSize = 14f
            paint.isFakeBoldText = true
            setTextColor(Color.parseColor("#F0FDF4"))
            setPadding(dp(14f), dp(13f), dp(14f), dp(13f))
            background = roundBg("#166534", "#22C55E", 12f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginEnd = dp(8f)
            }
            setOnClickListener { toggleOverlayService() }
        }
        val demoButton = Button(this).apply {
            text = "Try Live Demo"
            isAllCaps = false
            textSize = 13.5f
            paint.isFakeBoldText = true
            setTextColor(Color.parseColor("#ECFEFF"))
            setPadding(dp(12f), dp(13f), dp(12f), dp(13f))
            background = roundBg("#155E75", "#22D3EE", 12f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { startActivity(Intent(this@MainActivity, DemoActivity::class.java)) }
        }
        ctaRow.addView(launchButton)
        ctaRow.addView(demoButton)
        root.addView(ctaRow)

        // Permissions Card
        val permCard = makeCard("SETUP CHECKLIST")
        overlayBadge = addPermissionRow(permCard, "1. Draw Over Other Apps", "Required for floating circles & pins") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        accessBadge = addPermissionRow(permCard, "2. Tap Automation Service", "Performs taps (never reads screen text)") {
            showAccessibilityDisclosureAndOpenSettings()
        }
        notifBadge = addPermissionRow(permCard, "3. Notifications (Android 13+)", "Keeps the floating pill alive") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        root.addView(permCard, matchWidth(bottomMargin = 14))

        // Learned Visual Actions Card (Screenshot-based recognition!)
        val visualCard = makeCard("SMART VISUAL ACTIONS  (LEARN FROM SCREENSHOT)")
        visualCard.addView(TextView(this).apply {
            text = "Screenshot any button, box it, and teach Tap / Double-Tap / Hold / Slide. Recognizes shape & state variations across the app — add extra State examples anytime."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            setPadding(0, 0, 0, dp(8f))
        })
        val vHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8f))
        }
        visualCountLabel = TextView(this).apply {
            text = "0 learned actions"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        vHeader.addView(visualCountLabel)
        vHeader.addView(makeActionButton("📸 Capture", "#155E75", "#22D3EE") {
            launchVisualCapture(VisualTeachActivity.MODE_CREATE, null)
        })
        vHeader.addView(makeActionButton("Gallery", "#1E293B", "#38BDF8") {
            pendingTeachMode = VisualTeachActivity.MODE_CREATE
            pendingTeachRuleId = null
            pickScreenshotLauncher.launch(arrayOf("image/*"))
        })
        visualCard.addView(vHeader)
        visualRulesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        visualCard.addView(visualRulesContainer)
        root.addView(visualCard, matchWidth(bottomMargin = 14))

        // Saved Setups Card (in-app named presets!)
        val setupsCard = makeCard("SAVED SETUPS")
        val sHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6f))
        }
        sHeader.addView(TextView(this).apply {
            text = "Save & switch Watchers/Clickers setups in one tap"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        sHeader.addView(makeActionButton("+ Save Current", "#155E75", "#22D3EE") { showSaveSetupDialog() })
        setupsCard.addView(sHeader)
        savedSetupsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setupsCard.addView(savedSetupsContainer)
        root.addView(setupsCard, matchWidth(bottomMargin = 14))

        // Pixel Watchers Card
        val watchersCard = makeCard("PIXEL WATCHERS  (DETECT CHANGE)")
        val wHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6f))
        }
        watcherCountLabel = TextView(this).apply {
            text = "0 watchers"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        wHeader.addView(watcherCountLabel)
        wHeader.addView(makeActionButton("+ Add Watcher", "#155E75", "#22D3EE") { addQuickNode(NodeKind.WATCH_ZONE) })
        watchersCard.addView(wHeader)

        watchersCard.addView(TextView(this).apply {
            text = "Trigger % = how much of the circle must look different from its snapshot to fire its linked clickers.\nColors: Gray = Paused • Cyan = Watching • Amber = Near/Cooldown • Green = Triggered!"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            setPadding(0, 0, 0, dp(8f))
        })

        watchersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        watchersCard.addView(watchersContainer)
        root.addView(watchersCard, matchWidth(bottomMargin = 14))

        // Clickers Card
        val clickersCard = makeCard("CLICKERS  (TAP LOCATIONS)")
        val cHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6f))
        }
        clickerCountLabel = TextView(this).apply {
            text = "0 clickers"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        cHeader.addView(clickerCountLabel)
        cHeader.addView(makeActionButton("+ Add Clicker", "#166534", "#22C55E") { addQuickNode(NodeKind.AUTO_CLICK) })
        clickersCard.addView(cHeader)

        clickersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        clickersCard.addView(clickersContainer)

        val profileRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10f), 0, 0)
        }
        profileRow.addView(makeActionButton("Export JSON", "#212834", "#2D3643") {
            exportProfileLauncher.launch("overlay-profile.json")
        })
        profileRow.addView(makeActionButton("Import JSON", "#212834", "#2D3643") {
            importProfileLauncher.launch(arrayOf("application/json", "*/*"))
        })
        clickersCard.addView(profileRow)
        root.addView(clickersCard, matchWidth(bottomMargin = 14))

        // Overlay Settings Card
        val settingsCard = makeCard("OVERLAY SETTINGS")
        val profile = ProfileStore.get(this)

        val opacityLabel = TextView(this).apply {
            text = "Overlay Opacity: ${(profile.overlayOpacity * 100).toInt()}%"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
        }
        val opacitySeek = SeekBar(this).apply {
            max = 80
            progress = ((profile.overlayOpacity - 0.2f) * 100).toInt().coerceIn(0, 80)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    opacityLabel.text = "Overlay Opacity: ${20 + value}%"
                    if (fromUser) {
                        profile.overlayOpacity = (20 + value) / 100f
                        ProfileStore.save(this@MainActivity)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        settingsCard.addView(opacityLabel)
        settingsCard.addView(opacitySeek)

        settingsCard.addView(CheckBox(this).apply {
            text = "Show labels & connection badges"
            isChecked = profile.showLabels
            setTextColor(Color.parseColor("#E6EDF3"))
            setOnCheckedChangeListener { _, checked ->
                profile.showLabels = checked
                ProfileStore.save(this@MainActivity)
            }
        })
        settingsCard.addView(CheckBox(this).apply {
            text = "Show dashed connector arrows"
            isChecked = profile.showConnectors
            setTextColor(Color.parseColor("#E6EDF3"))
            setOnCheckedChangeListener { _, checked ->
                profile.showConnectors = checked
                ProfileStore.save(this@MainActivity)
            }
        })
        settingsCard.addView(CheckBox(this).apply {
            text = "Vibrate briefly when a Watcher triggers"
            isChecked = profile.hapticOnTrigger
            setTextColor(Color.parseColor("#E6EDF3"))
            setOnCheckedChangeListener { _, checked ->
                profile.hapticOnTrigger = checked
                ProfileStore.save(this@MainActivity)
            }
        })
        root.addView(settingsCard, matchWidth(bottomMargin = 14))

        // Privacy Card
        val privacyCard = makeCard("PRIVACY & DISCLOSURES")
        privacyCard.addView(TextView(this).apply {
            text = "No Internet permission. All frames & taps stay 100% on your device."
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 12f
            setPadding(0, 0, 0, dp(8f))
        })
        val infoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        infoRow.addView(makeActionButton("Privacy Policy", "#212834", "#2D3643") { showPrivacyDialog() })
        infoRow.addView(makeActionButton("Accessibility Info", "#212834", "#2D3643") { showAccessibilityDisclosureAndOpenSettings() })
        privacyCard.addView(infoRow)
        root.addView(privacyCard, matchWidth(bottomMargin = 8))

        return scroll
    }

    private fun refreshLists() {
        val profile = ProfileStore.get(this)
        val watchers = profile.watchers
        val clickers = profile.clickers

        watcherCountLabel.text = if (watchers.size == 1) "1 watcher" else "${watchers.size} watchers"
        clickerCountLabel.text = if (clickers.size == 1) "1 clicker" else "${clickers.size} clickers"

        // Render Saved Setups
        savedSetupsContainer.removeAllViews()
        val setups = ProfileStore.getSavedSetups(this)
        if (setups.isEmpty()) {
            savedSetupsContainer.addView(TextView(this).apply {
                text = "No saved setups yet. Arrange your Watchers & Clickers, then tap '+ Save Current'."
                setTextColor(Color.parseColor("#64748B"))
                textSize = 11.5f
            })
        } else {
            for (s in setups) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(9f), dp(7f), dp(7f), dp(7f))
                    background = roundBg("#1C222B", "#273142", 9f)
                }
                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(TextView(this).apply {
                    text = s.name
                    setTextColor(Color.parseColor("#E6EDF3"))
                    textSize = 13f
                    paint.isFakeBoldText = true
                })
                info.addView(TextView(this).apply {
                    text = "${s.watcherCount} watcher(s) • ${s.clickerCount} clicker(s)"
                    setTextColor(Color.parseColor("#8B949E"))
                    textSize = 11f
                })
                row.addView(info)
                row.addView(makeActionButton("Load", "#166534", "#22C55E") {
                    ProfileStore.loadSetup(this, s.id)
                    Toast.makeText(this, "Loaded '${s.name}'!", Toast.LENGTH_SHORT).show()
                })
                row.addView(makeActionButton("×", "#7F1D1D", "#EF4444") {
                    ProfileStore.deleteSetup(this, s.id)
                })
                savedSetupsContainer.addView(row, matchWidth(bottomMargin = 6))
            }
        }

        // Render Watchers
        watchersContainer.removeAllViews()
        if (watchers.isEmpty()) {
            watchersContainer.addView(TextView(this).apply {
                text = "No watchers yet. Tap '+ Add Watcher' or 'Try Live Demo'."
                setTextColor(Color.parseColor("#64748B"))
                textSize = 12f
            })
        } else {
            for (w in watchers) {
                val code = profile.shortCode(w)
                val linked = profile.linkedClickerNodesFor(w)
                val linkDesc = if (linked.isNotEmpty()) {
                    "→ " + linked.joinToString(" → ") { (l, c) ->
                        val d = if (l.delayBeforeMs > 0) " (${l.delayBeforeMs}ms)" else ""
                        "${profile.shortCode(c)}$d"
                    }
                } else if (w.tapCenterIfNoLinks) {
                    "→ Taps center of circle"
                } else {
                    "→ No clickers linked"
                }

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                    background = roundBg("#1C222B", "#273142", 9f)
                }
                row.addView(CheckBox(this).apply {
                    isChecked = w.enabled
                    setOnCheckedChangeListener { _, checked ->
                        w.enabled = checked
                        ProfileStore.save(this@MainActivity)
                    }
                })
                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val modeTag = buildString {
                    when (w.detectionMode) {
                        com.overlaycontrol.app.model.DetectionMode.COLOR_MATCH -> append("Color ${w.targetColorHex}")
                        com.overlaycontrol.app.model.DetectionMode.FRAME_TO_FRAME -> append("Motion")
                        else -> append("Snapshot")
                    }
                    if (w.useShapeMask) append(" + Shape Mask")
                }
                info.addView(TextView(this).apply {
                    text = "$code · ${w.name}  ($modeTag ≥${OverlayNode.formatPct(w.changeThresholdPercent)}%)"
                    setTextColor(Color.parseColor(if (w.enabled) "#E6EDF3" else "#64748B"))
                    textSize = 12.5f
                    paint.isFakeBoldText = true
                })
                info.addView(TextView(this).apply {
                    text = linkDesc
                    setTextColor(Color.parseColor("#22D3EE"))
                    textSize = 11.5f
                })
                row.addView(info)
                row.addView(makeActionButton("Links", "#155E75", "#22D3EE") { showLinkDialog(w) })
                row.addView(makeActionButton("×", "#7F1D1D", "#EF4444") { ProfileStore.removeNode(this, w.id) })
                watchersContainer.addView(row, matchWidth(bottomMargin = 6))
            }
        }

        // Render Clickers
        clickersContainer.removeAllViews()
        if (clickers.isEmpty()) {
            clickersContainer.addView(TextView(this).apply {
                text = "No clickers yet. Tap '+ Add Clicker' or add them inside any Watcher."
                setTextColor(Color.parseColor("#64748B"))
                textSize = 12f
            })
        } else {
            for (c in clickers) {
                val code = profile.shortCode(c)
                val controllers = profile.controllersOf(c.id)
                val outgoing = profile.linkedTargetsFor(c)
                val inDesc = when {
                    controllers.isNotEmpty() -> "⚡ From: " + controllers.joinToString(", ") { (src, s) -> "${profile.shortCode(src)} (#$s)" }
                    c.autoRepeatOnTimer -> "⏱ Timer: every ${c.intervalMs} ms"
                    else -> "Manual / unlinked"
                }
                val outDesc = if (outgoing.isNotEmpty()) {
                    "  → " + outgoing.joinToString(", ") { (l, t) ->
                        val d = if (l.delayBeforeMs > 0) " (${l.delayBeforeMs}ms)" else ""
                        "${profile.shortCode(t)}$d"
                    }
                } else ""

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                    background = roundBg("#1C222B", "#273142", 9f)
                }
                row.addView(CheckBox(this).apply {
                    isChecked = c.enabled
                    setOnCheckedChangeListener { _, checked ->
                        c.enabled = checked
                        ProfileStore.save(this@MainActivity)
                    }
                })
                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(TextView(this).apply {
                    text = "$code · ${c.name}  (X=${c.x}, Y=${c.y})"
                    setTextColor(Color.parseColor(if (c.enabled) "#E6EDF3" else "#64748B"))
                    textSize = 12.5f
                    paint.isFakeBoldText = true
                })
                info.addView(TextView(this).apply {
                    text = inDesc + outDesc
                    setTextColor(Color.parseColor(if (controllers.isNotEmpty() || outgoing.isNotEmpty()) "#4ADE80" else "#94A3B8"))
                    textSize = 11f
                })
                row.addView(info)
                row.addView(makeActionButton("Links", "#155E75", "#22D3EE") { showLinkDialog(c) })
                row.addView(makeActionButton("×", "#7F1D1D", "#EF4444") { ProfileStore.removeNode(this, c.id) })
                clickersContainer.addView(row, matchWidth(bottomMargin = 6))
            }
        }
    }

    private fun showSaveSetupDialog() {
        val profile = ProfileStore.get(this)
        if (profile.nodes.isEmpty()) {
            Toast.makeText(this, "Add a Watcher or Clicker before saving.", Toast.LENGTH_SHORT).show()
            return
        }
        val input = android.widget.EditText(this).apply {
            hint = "e.g., S-Path Route, Boss Loop..."
            setSingleLine()
            setText("Setup ${ProfileStore.getSavedSetups(this@MainActivity).size + 1}")
            selectAll()
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
        }
        AlertDialog.Builder(this)
            .setTitle("Save Current Setup")
            .setMessage("Saves ${profile.watchers.size} watcher(s), ${profile.clickers.size} clicker(s), links, delays, colors, and positions.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                val saved = ProfileStore.saveCurrentSetup(this, name)
                Toast.makeText(this, "Saved '${saved.name}'!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLinkDialog(source: OverlayNode) {
        val profile = ProfileStore.get(this)
        val candidates = profile.nodes.filter { it.id != source.id }
        if (candidates.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Link Targets to ${source.name}")
                .setMessage("No other clickers or watchers exist yet. Create a new Clicker and link it automatically?")
                .setPositiveButton("Add & Link Clicker") { _, _ ->
                    val c = addQuickNode(NodeKind.AUTO_CLICK, autoRepeat = false)
                    source.setLinked(c.id, true, 0)
                    ProfileStore.save(this)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val labels = candidates.map { n ->
            val kind = if (n.isWatchZone) "Watcher" else "Clicker"
            "${profile.shortCode(n)} · ${n.name} ($kind • X=${n.x}, Y=${n.y})"
        }.toTypedArray()
        val checked = BooleanArray(candidates.size) { i -> source.isLinkedTo(candidates[i].id) }

        AlertDialog.Builder(this)
            .setTitle("${profile.shortCode(source)} · ${source.name} triggers:")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Save Links") { _, _ ->
                for (i in candidates.indices) {
                    val t = candidates[i]
                    if (checked[i]) {
                        val defaultDelay = if (source.linkedClickers.isEmpty()) 0 else 250
                        source.setLinked(t.id, true, defaultDelay)
                        if (t.isClicker) t.autoRepeatOnTimer = false
                    } else {
                        source.setLinked(t.id, false)
                    }
                }
                ProfileStore.save(this)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addQuickNode(kind: NodeKind, autoRepeat: Boolean = true): OverlayNode {
        val metrics = ScreenUtils.getRealScreenMetrics(this)
        val palette = listOf("#22D3EE", "#A855F7", "#F59E0B", "#22C55E", "#EC4899")
        val node = if (kind == NodeKind.WATCH_ZONE) {
            val n = ProfileStore.nextWatcherNumber(this)
            OverlayNode(
                name = "Watch $n",
                kind = NodeKind.WATCH_ZONE,
                colorHex = palette[(n - 1) % palette.size],
                x = metrics.widthPx / 2,
                y = (metrics.heightPx * 0.40f).toInt(),
                radiusPx = 115,
                changeThresholdPercent = 10.0,
                intervalMs = 100
            )
        } else {
            val n = ProfileStore.nextClickerNumber(this)
            val offset = ((n - 1) % 4) * 90 - 70
            OverlayNode(
                name = "Click $n",
                kind = NodeKind.AUTO_CLICK,
                colorHex = "#22C55E",
                x = metrics.widthPx / 2 + offset,
                y = (metrics.heightPx * 0.58f).toInt(),
                autoRepeatOnTimer = autoRepeat
            )
        }
        ProfileStore.addNode(this, node)
        return node
    }

    private fun makeCard(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        background = roundBg("#161B22", "#2D3643", 12f)
        addView(TextView(this@MainActivity).apply {
            text = title
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 11f
            paint.isFakeBoldText = true
            letterSpacing = 0.08f
            setPadding(0, 0, 0, dp(8f))
        })
    }

    private fun addPermissionRow(
        parent: LinearLayout,
        title: String,
        subtitle: String,
        onTap: () -> Unit
    ): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
            background = roundBg("#1C222B", "#273142", 8f)
            setOnClickListener { onTap() }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 13.5f
            paint.isFakeBoldText = true
        })
        texts.addView(TextView(this).apply {
            text = subtitle
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 11.5f
        })
        val badge = TextView(this).apply {
            text = "MISSING"
            textSize = 10.5f
            paint.isFakeBoldText = true
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
        }
        row.addView(texts)
        row.addView(badge)
        parent.addView(row, matchWidth(bottomMargin = 7))
        return badge
    }

    private fun makeActionButton(label: String, bgHex: String, borderHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 11.5f
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = roundBg(bgHex, borderHex, 8f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34f)
            ).apply { marginEnd = dp(5f) }
            setOnClickListener { onClick() }
        }

    private fun roundBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1f), Color.parseColor(strokeHex))
        }

    private fun matchWidth(bottomMargin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { this.bottomMargin = dp(bottomMargin.toFloat()) }

    private fun launchVisualCapture(mode: String, ruleId: String?) {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant 'Draw Over Other Apps' first for live screen capture.", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val intent = Intent(this, ProjectionPermissionActivity::class.java).apply {
            putExtra(ProjectionPermissionActivity.EXTRA_MODE, ProjectionPermissionActivity.MODE_CAPTURE_TEACH)
            putExtra(ProjectionPermissionActivity.EXTRA_TEACH_MODE, mode)
            if (!ruleId.isNullOrBlank()) putExtra(ProjectionPermissionActivity.EXTRA_RULE_ID, ruleId)
        }
        startActivity(intent)
    }

    private fun showAddExamplePicker(rule: VisualRule, isPositive: Boolean) {
        val mode = if (isPositive) VisualTeachActivity.MODE_ADD_POSITIVE else VisualTeachActivity.MODE_ADD_NEGATIVE
        val label = if (isPositive) "Add State Example for '${rule.name}'" else "Mark 'Not This' for '${rule.name}'"
        AlertDialog.Builder(this)
            .setTitle(label)
            .setItems(arrayOf("Take Live Screenshot", "Pick Screenshot from Gallery")) { _, which ->
                if (which == 0) {
                    launchVisualCapture(mode, rule.id)
                } else {
                    pendingTeachMode = mode
                    pendingTeachRuleId = rule.id
                    pickScreenshotLauncher.launch(arrayOf("image/*"))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshVisualRulesList() {
        val rules = VisualRuleStore.getAll(this)
        visualCountLabel.text = "${rules.size} learned action${if (rules.size == 1) "" else "s"}"
        visualRulesContainer.removeAllViews()

        if (rules.isEmpty()) {
            visualRulesContainer.addView(TextView(this).apply {
                text = "No learned actions yet. Tap '📸 Capture', 'Gallery', or use the 📸 button on the floating pill while in another app."
                setTextColor(Color.parseColor("#64748B"))
                textSize = 12f
            })
            return
        }

        for (rule in rules) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
                background = roundBg("#1C222B", if (rule.enabled) "#2D3643" else "#1E293B", 10f)
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            // Thumbnail preview of learned button
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundBg("#0F172A", "#334155", 6f)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(dp(56f), dp(42f)).apply { marginEnd = dp(10f) }
            }
            val firstEx = rule.primaryExample
            if (firstEx != null) {
                VisualRuleStore.loadThumbnail(this, firstEx.fileName)?.let { thumb.setImageBitmap(it) }
            }
            top.addView(thumb)

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val scorePct = (rule.liveScore * 100).toInt()
            val liveTxt = if (scorePct > 0) " • Live $scorePct%" else ""
            info.addView(TextView(this).apply {
                text = "${rule.name}  [${rule.actionType.badge}]"
                setTextColor(Color.parseColor(if (rule.enabled) "#E6EDF3" else "#64748B"))
                textSize = 13.5f
                paint.isFakeBoldText = true
            })
            info.addView(TextView(this).apply {
                text = "${rule.matchMode.label} • ${rule.searchScope.label} • ≥${rule.thresholdPercent}%"
                setTextColor(Color.parseColor("#38BDF8"))
                textSize = 11f
            })
            info.addView(TextView(this).apply {
                text = "${rule.positiveExamples.size} state(s) · ${rule.negativeExamples.size} neg • ${rule.statusText}$liveTxt"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 10.5f
            })
            top.addView(info)

            top.addView(makeActionButton(
                if (rule.enabled) "ON" else "OFF",
                if (rule.enabled) "#166534" else "#334155",
                if (rule.enabled) "#22C55E" else "#475569"
            ) {
                rule.enabled = !rule.enabled
                VisualRuleStore.save(this, notify = true)
            })
            card.addView(top)

            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8f), 0, 0)
            }
            actions.addView(makeActionButton("Edit", "#155E75", "#22D3EE") {
                val refFile = VisualRuleStore.ruleReferenceFile(this, rule.id)
                val primaryFile = rule.primaryExample?.fileName
                if (refFile.exists()) {
                    startActivity(Intent(this, VisualTeachActivity::class.java).apply {
                        putExtra(VisualTeachActivity.EXTRA_TEACH_MODE, VisualTeachActivity.MODE_EDIT)
                        putExtra(VisualTeachActivity.EXTRA_RULE_ID, rule.id)
                        putExtra(VisualTeachActivity.EXTRA_IMAGE_PATH, refFile.absolutePath)
                    })
                } else if (!primaryFile.isNullOrBlank()) {
                    val cropFile = java.io.File(filesDir, "visual_rules/$primaryFile")
                    startActivity(Intent(this, VisualTeachActivity::class.java).apply {
                        putExtra(VisualTeachActivity.EXTRA_TEACH_MODE, VisualTeachActivity.MODE_EDIT)
                        putExtra(VisualTeachActivity.EXTRA_RULE_ID, rule.id)
                        putExtra(VisualTeachActivity.EXTRA_IMAGE_PATH, cropFile.absolutePath)
                        putExtra(VisualTeachActivity.EXTRA_IS_CROP_ONLY, true)
                    })
                } else {
                    launchVisualCapture(VisualTeachActivity.MODE_EDIT, rule.id)
                }
            })
            actions.addView(makeActionButton("+ State", "#1E3A5F", "#38BDF8") {
                showAddExamplePicker(rule, isPositive = true)
            })
            actions.addView(makeActionButton("✗ Neg", "#3F1D2E", "#F43F5E") {
                showAddExamplePicker(rule, isPositive = false)
            })
            actions.addView(makeActionButton("×", "#7F1D1D", "#EF4444") {
                AlertDialog.Builder(this)
                    .setTitle("Delete '${rule.name}'?")
                    .setMessage("This removes the learned rule and its saved local example crops.")
                    .setPositiveButton("Delete") { _, _ ->
                        VisualRuleStore.delete(this, rule.id)
                        OverlayControllerService.instance?.invalidateVisualRule(rule.id)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            })
            card.addView(actions)
            visualRulesContainer.addView(card, matchWidth(bottomMargin = 8))
        }
    }

    private fun refreshStatus() {
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasAccess = AutoClickAccessibilityService.isEnabledInSettings(this)
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else true

        setBadge(overlayBadge, hasOverlay, "READY", "GRANT")
        setBadge(accessBadge, hasAccess, "ON", "ENABLE")
        setBadge(notifBadge, hasNotif, "ON", "ALLOW")

        val running = OverlayControllerService.instance != null
        launchButton.text = if (running) "STOP OVERLAY" else "START OVERLAY"
        launchButton.background = roundBg(
            if (running) "#7F1D1D" else "#166534",
            if (running) "#EF4444" else "#22C55E",
            12f
        )
    }

    private fun setBadge(view: TextView, ok: Boolean, okText: String, todoText: String) {
        view.text = if (ok) okText else todoText
        view.setTextColor(Color.parseColor(if (ok) "#4ADE80" else "#FBBF24"))
        view.background = roundBg(
            if (ok) "#14532D" else "#451A03",
            if (ok) "#22C55E" else "#F59E0B",
            6f
        )
    }

    private fun toggleOverlayService() {
        if (OverlayControllerService.instance != null) {
            stopService(Intent(this, OverlayControllerService::class.java))
            launchButton.postDelayed({ refreshStatus() }, 180L)
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant 'Draw Over Other Apps' first.", Toast.LENGTH_SHORT).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }

        ContextCompat.startForegroundService(this, Intent(this, OverlayControllerService::class.java))
        launchButton.postDelayed({ refreshStatus() }, 250L)
    }

    private fun showAccessibilityDisclosureAndOpenSettings() {
        AlertDialog.Builder(this)
            .setTitle(R.string.accessibility_disclosure_title)
            .setMessage(R.string.accessibility_disclosure_body)
            .setPositiveButton("Continue to Settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPrivacyDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.privacy_policy_title)
            .setMessage(R.string.privacy_policy_body)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun exportProfileToUri(uri: Uri) {
        runCatching {
            contentResolver.openOutputStream(uri)?.use { it.write(ProfileStore.get(this).toJsonString().toByteArray()) }
            Toast.makeText(this, "Profile exported.", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "Export failed: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importProfileFromUri(uri: Uri) {
        runCatching {
            val json = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: error("Could not read file")
            ProfileStore.replaceProfile(this, AppProfile.fromJsonString(json))
            Toast.makeText(this, "Profile imported.", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "Import failed: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }
}
