package com.overlaycontrol.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.overlaycontrol.app.R
import com.overlaycontrol.app.data.ProfileStore
import com.overlaycontrol.app.data.VisualRuleStore
import com.overlaycontrol.app.engine.AutomationCoordinator
import com.overlaycontrol.app.engine.ScreenUtils
import com.overlaycontrol.app.model.DetectionMode
import com.overlaycontrol.app.model.NodeKind
import com.overlaycontrol.app.model.OverlayNode
import com.overlaycontrol.app.ui.MainActivity
import com.overlaycontrol.app.ui.ProjectionPermissionActivity
import com.overlaycontrol.app.ui.VisualTeachActivity
import com.overlaycontrol.app.ui.overlay.ConnectorOverlayView
import com.overlaycontrol.app.ui.overlay.NodeOverlayView

/**
 * Foreground service hosting:
 *  1) Floating control pill (clear labels, collapsible)
 *  2) Chained dashed connector arrows (Watcher -> #1 Clicker -> #2 Clicker)
 *  3) Draggable/resizable Pixel Watchers (W1, W2...) & Clickers (C1, C2...)
 *  4) Intuitive floating inspector with Linked Clickers checklist & plain-English Trigger % help
 */
class OverlayControllerService : Service(), ProfileStore.Listener {

    private lateinit var wm: WindowManager
    private lateinit var coordinator: AutomationCoordinator

    private var connectorView: ConnectorOverlayView? = null
    private var controlPill: LinearLayout? = null
    private var controlParams: WindowManager.LayoutParams? = null
    private var inspectorOverlay: LinearLayout? = null

    private var startBtn: TextView? = null
    private var lockBtn: ImageView? = null
    private var statusChip: TextView? = null
    private var collapseBtn: TextView? = null
    private var extraBtnsContainer: LinearLayout? = null
    private var permissionBanner: LinearLayout? = null

    private val nodeViews = LinkedHashMap<String, NodeOverlayView>()

    private var isEditMode = true
    private var isCollapsed = false
    private var selectedNodeId: String? = null

    private var inspectorChangeBar: ProgressBar? = null
    private var inspectorChangeText: TextView? = null

    private val accessibilityListener: (Boolean) -> Unit = {
        controlPill?.post { updatePillAccessibilityBadge() }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        startForegroundSafe(hasProjection = false)

        coordinator = AutomationCoordinator(
            context = this,
            onStateChanged = { running -> updateControlPillUi(running) },
            onVisualUpdate = { refreshAllNodeVisuals() },
            onStatusMessage = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        )

        ProfileStore.addListener(this)
        AutoClickAccessibilityService.addStateListener(accessibilityListener)
        if (Settings.canDrawOverlays(this)) {
            addConnectorOverlay()
            addControlPill()
            syncNodeViews()
            updatePillAccessibilityBadge()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_WITH_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (data != null) {
                    startForegroundSafe(hasProjection = true)
                    if (isEditMode) setEditMode(false)
                    coordinator.start(resultCode, data)
                }
            }
            ACTION_DETECT_SHAPE_WITH_PROJECTION, ACTION_PICK_COLOR_WITH_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                val nodeId = intent.getStringExtra(EXTRA_NODE_ID)
                val node = nodeId?.let { ProfileStore.findNode(this, it) }
                val pickColor = intent.action == ACTION_PICK_COLOR_WITH_PROJECTION
                if (data != null && node != null) {
                    startForegroundSafe(hasProjection = true)
                    // Temporarily hide Watcher overlay tint/center-dot so shape capture sees pure underlying pixels
                    nodeViews[node.id]?.visibility = View.INVISIBLE
                    coordinator.captureOneShotShape(node, resultCode, data, pickDominantColor = pickColor) { _ ->
                        nodeViews[node.id]?.visibility = View.VISIBLE
                        startForegroundSafe(hasProjection = false)
                        ProfileStore.save(this@OverlayControllerService, notify = false)
                        refreshAllNodeVisuals()
                        if (selectedNodeId == node.id) showInspector(node)
                    }
                }
            }
            ACTION_CAPTURE_TEACH_WITH_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                val ruleId = intent.getStringExtra(EXTRA_RULE_ID)
                val teachMode = intent.getStringExtra(EXTRA_TEACH_MODE) ?: VisualTeachActivity.MODE_CREATE
                if (data != null) {
                    startForegroundSafe(hasProjection = true)
                    // Temporarily hide all overlay windows so the taught screenshot is crystal clean
                    setAllOverlaysVisible(false)
                    coordinator.captureOneShotScreenshot(resultCode, data, delayMs = 600L) { bmp ->
                        setAllOverlaysVisible(true)
                        startForegroundSafe(hasProjection = false)
                        if (bmp != null) {
                            val file = VisualRuleStore.saveTempCapture(this@OverlayControllerService, bmp)
                            bmp.recycle()
                            val teachIntent = Intent(this@OverlayControllerService, VisualTeachActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                putExtra(VisualTeachActivity.EXTRA_IMAGE_PATH, file.absolutePath)
                                putExtra(VisualTeachActivity.EXTRA_TEACH_MODE, teachMode)
                                if (!ruleId.isNullOrBlank()) putExtra(VisualTeachActivity.EXTRA_RULE_ID, ruleId)
                            }
                            startActivity(teachIntent)
                        } else {
                            Toast.makeText(this@OverlayControllerService, "Could not capture screen.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            ACTION_PROJECTION_DENIED -> {
                Toast.makeText(this, "Screen capture cancelled — permission is needed to watch or capture.", Toast.LENGTH_SHORT).show()
            }
            ACTION_TOGGLE_START -> handleStartStopTapped()
            ACTION_SELECT_NODE -> {
                val id = intent.getStringExtra(EXTRA_NODE_ID)
                val node = id?.let { ProfileStore.findNode(this, it) }
                if (node != null) {
                    if (!isEditMode) setEditMode(true)
                    selectedNodeId = node.id
                    refreshAllNodeVisuals()
                    showInspector(node)
                }
            }
            ACTION_REFRESH -> syncNodeViews()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onProfileChanged() {
        syncNodeViews()
    }

    override fun onDestroy() {
        ProfileStore.removeListener(this)
        AutoClickAccessibilityService.removeStateListener(accessibilityListener)
        coordinator.release()
        removePermissionBanner()
        removeInspector()
        removeAllNodeViews()
        connectorView?.let { runCatching { wm.removeView(it) } }
        connectorView = null
        controlPill?.let { runCatching { wm.removeView(it) } }
        controlPill = null
        instance = null
        super.onDestroy()
    }

    private fun startForegroundSafe(hasProjection: Boolean) {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (hasProjection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            if (type != 0) startForeground(NOTIFICATION_ID, notif, type)
            else startForeground(NOTIFICATION_ID, notif)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, OverlayControllerService::class.java).apply { action = ACTION_STOP_SERVICE },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_overlay_stat)
            .setContentTitle("OverlayControlAutomata active")
            .setContentText("Tap Start on the floating pill to begin")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Close", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "OverlayControlAutomata", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Keeps the floating overlay controls active"
        }
        manager.createNotificationChannel(channel)
    }

    private fun applyCutoutMode(params: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun addConnectorOverlay() {
        val view = ConnectorOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Keep fullscreen connector window <= 0.72 so Android's untrusted-touch protection never blocks taps
            alpha = 0.72f
            applyCutoutMode(this)
        }
        connectorView = view
        wm.addView(view, params)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addControlPill() {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7f), dp(5f), dp(7f), dp(5f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB0D1117"))
                cornerRadius = dp(24f).toFloat()
                setStroke(dp(1.2f), Color.parseColor("#2D3643"))
            }
        }

        val dragHandle = TextView(this).apply {
            text = "⋮⋮"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 15f
            setPadding(dp(5f), dp(4f), dp(6f), dp(4f))
        }
        pill.addView(dragHandle)

        startBtn = makePillButton("▶ Start", "#166534", "#22C55E") { handleStartStopTapped() }
        pill.addView(startBtn)

        statusChip = TextView(this).apply {
            text = ""
            textSize = 10f
            paint.isFakeBoldText = true
            setPadding(dp(6f), dp(3f), dp(6f), dp(3f))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(4f) }
            setOnClickListener {
                if (AutoClickAccessibilityService.instance == null) showAccessibilityMissingBanner()
            }
        }
        pill.addView(statusChip)

        val extras = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        extraBtnsContainer = extras

        lockBtn = ImageView(this).apply {
            val pad = dp(6f)
            setPadding(pad, pad, pad, pad)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(dp(32f), dp(30f)).apply {
                marginStart = dp(3f)
            }
            setOnClickListener { setEditMode(!isEditMode) }
        }
        updateLockButtonUi()
        extras.addView(lockBtn)
        extras.addView(makePillButton("📸", "#1E3A5F", "#38BDF8") { launchScreenshotTeach() })
        extras.addView(makePillButton("+W", "#212834", "#22D3EE") { addNode(NodeKind.WATCH_ZONE) })
        extras.addView(makePillButton("+C", "#212834", "#22C55E") { addNode(NodeKind.AUTO_CLICK) })
        extras.addView(makePillButton("☰", "#212834", "#38BDF8") { showFloatingAssetsPanel() })
        extras.addView(makePillButton("💾", "#212834", "#A78BFA") { showFloatingSetupsPanel() })
        extras.addView(makePillButton("✕", "#7F1D1D", "#EF4444") { stopSelf() })
        pill.addView(extras)

        collapseBtn = makePillButton("‹", "#1C222B", "#2D3643") {
            isCollapsed = !isCollapsed
            extraBtnsContainer?.visibility = if (isCollapsed) View.GONE else View.VISIBLE
            collapseBtn?.text = if (isCollapsed) "›" else "‹"
        }
        pill.addView(collapseBtn)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12f)
            y = (ScreenUtils.getRealScreenMetrics(this@OverlayControllerService).heightPx * 0.64f).toInt()
            applyCutoutMode(this)
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        dragHandle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (ev.rawX - touchX).toInt()
                    params.y = startY + (ev.rawY - touchY).toInt()
                    runCatching { wm.updateViewLayout(pill, params) }
                    true
                }
                else -> false
            }
        }

        controlPill = pill
        controlParams = params
        wm.addView(pill, params)
    }

    private fun makePillButton(label: String, bgHex: String, borderHex: String, onClick: () -> Unit): TextView {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 11.5f
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            setPadding(dp(6.5f), dp(6f), dp(6.5f), dp(6f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(16f).toFloat()
                setStroke(dp(1f), Color.parseColor(borderHex))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(3f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun handleStartStopTapped() {
        if (coordinator.isRunning) {
            coordinator.stop()
            // Immediately unlock pins & restore connector arrows so everything is draggable right away
            if (!isEditMode) setEditMode(true)
            return
        }

        if (AutoClickAccessibilityService.instance == null) {
            showAccessibilityMissingBanner()
            return
        }
        removePermissionBanner()

        val needsCapture = coordinator.hasAnyCaptureRequirement() && !coordinator.hasActiveCapture()
        if (needsCapture) {
            val intent = Intent(this, ProjectionPermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } else {
            if (isEditMode) setEditMode(false)
            coordinator.start()
        }
    }

    fun invalidateVisualRule(ruleId: String? = null) {
        coordinator.invalidateVisualRuleCache(ruleId)
    }

    fun launchScreenshotTeach(
        teachMode: String = VisualTeachActivity.MODE_CREATE,
        ruleId: String? = null
    ) {
        // If automation is already capturing live frames, reuse the active projection
        // instead of interrupting & stopping the running capture session!
        if (coordinator.isRunning && coordinator.hasActiveCapture()) {
            setAllOverlaysVisible(false)
            controlPill?.postDelayed({
                val bmp = coordinator.captureCurrentFrameBitmap()
                setAllOverlaysVisible(true)
                if (bmp != null) {
                    val file = VisualRuleStore.saveTempCapture(this@OverlayControllerService, bmp)
                    bmp.recycle()
                    val teachIntent = Intent(this@OverlayControllerService, VisualTeachActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra(VisualTeachActivity.EXTRA_IMAGE_PATH, file.absolutePath)
                        putExtra(VisualTeachActivity.EXTRA_TEACH_MODE, teachMode)
                        if (!ruleId.isNullOrBlank()) putExtra(VisualTeachActivity.EXTRA_RULE_ID, ruleId)
                    }
                    startActivity(teachIntent)
                } else {
                    Toast.makeText(this@OverlayControllerService, "Could not grab live frame.", Toast.LENGTH_SHORT).show()
                }
            }, 120L) ?: run {
                val bmp = coordinator.captureCurrentFrameBitmap()
                setAllOverlaysVisible(true)
                if (bmp != null) {
                    val file = VisualRuleStore.saveTempCapture(this, bmp)
                    bmp.recycle()
                    startActivity(Intent(this, VisualTeachActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra(VisualTeachActivity.EXTRA_IMAGE_PATH, file.absolutePath)
                        putExtra(VisualTeachActivity.EXTRA_TEACH_MODE, teachMode)
                        if (!ruleId.isNullOrBlank()) putExtra(VisualTeachActivity.EXTRA_RULE_ID, ruleId)
                    })
                }
            }
            return
        }

        val intent = Intent(this, ProjectionPermissionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(ProjectionPermissionActivity.EXTRA_MODE, ProjectionPermissionActivity.MODE_CAPTURE_TEACH)
            putExtra(ProjectionPermissionActivity.EXTRA_TEACH_MODE, teachMode)
            if (!ruleId.isNullOrBlank()) putExtra(ProjectionPermissionActivity.EXTRA_RULE_ID, ruleId)
        }
        startActivity(intent)
    }

    private fun setAllOverlaysVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.INVISIBLE
        controlPill?.visibility = v
        connectorView?.visibility = v
        inspectorOverlay?.visibility = v
        nodeViews.values.forEach { it.visibility = v }
    }

    private fun updatePillAccessibilityBadge() {
        val chip = statusChip ?: return
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        if (AutoClickAccessibilityService.instance == null) {
            chip.visibility = View.VISIBLE
            chip.text = "! A11y"
            chip.setTextColor(Color.parseColor("#FBBF24"))
            chip.background = GradientDrawable().apply {
                setColor(Color.parseColor("#451A03"))
                cornerRadius = dp(10f).toFloat()
                setStroke(dp(1f), Color.parseColor("#F59E0B"))
            }
        } else if (coordinator.isRunning) {
            chip.visibility = View.VISIBLE
            chip.text = "●"
            chip.setTextColor(Color.parseColor("#4ADE80"))
            chip.background = GradientDrawable().apply {
                setColor(Color.parseColor("#14532D"))
                cornerRadius = dp(10f).toFloat()
                setStroke(dp(1f), Color.parseColor("#22C55E"))
            }
            removePermissionBanner()
        } else {
            chip.visibility = View.GONE
        }
    }

    private fun showAccessibilityMissingBanner() {
        removePermissionBanner()
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FC161B22"))
                cornerRadius = dp(14f).toFloat()
                setStroke(dp(1.5f), Color.parseColor("#F59E0B"))
            }
        }
        card.addView(TextView(this).apply {
            text = "⚠ Turn ON Accessibility Service First"
            setTextColor(Color.parseColor("#FBBF24"))
            textSize = 14f
            paint.isFakeBoldText = true
        })
        card.addView(TextView(this).apply {
            text = "Android requires 'OverlayControlAutomata Tap Service' to be enabled in Accessibility Settings (on Samsung, look under Installed apps).\n\nWithout it, Start cannot watch or tap."
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12f
            setPadding(0, dp(4f), 0, dp(10f))
        })
        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btns.addView(makeSmallButton("Dismiss") { removePermissionBanner() })
        btns.addView(makeSmallButton("Open Settings", bgHex = "#166534") {
            removePermissionBanner()
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        })
        card.addView(btns)

        val params = WindowManager.LayoutParams(
            ScreenUtils.getRealScreenMetrics(this).widthPx - dp(32f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            applyCutoutMode(this)
        }
        permissionBanner = card
        wm.addView(card, params)
    }

    private fun removePermissionBanner() {
        permissionBanner?.let { runCatching { wm.removeView(it) } }
        permissionBanner = null
    }

    private fun updateControlPillUi(running: Boolean) {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        startBtn?.text = if (running) "■ Stop" else "▶ Start"
        startBtn?.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (running) "#7F1D1D" else "#166534"))
            cornerRadius = dp(16f).toFloat()
            setStroke(dp(1f), Color.parseColor(if (running) "#EF4444" else "#22C55E"))
        }
        if (!running && !isEditMode) {
            setEditMode(true)
        }
        updatePillAccessibilityBadge()
    }

    private fun setEditMode(editMode: Boolean) {
        isEditMode = editMode
        updateLockButtonUi()
        if (!editMode) {
            selectedNodeId = null
            removeInspector()
        }
        syncNodeViews()
    }

    private fun updateLockButtonUi() {
        val btn = lockBtn ?: return
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        if (isEditMode) {
            btn.setImageResource(R.drawable.ic_lock_open)
            btn.contentDescription = "Unlocked (Edit Mode)"
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor("#155E75"))
                cornerRadius = dp(16f).toFloat()
                setStroke(dp(1.2f), Color.parseColor("#22D3EE"))
            }
        } else {
            btn.setImageResource(R.drawable.ic_lock_closed)
            btn.contentDescription = "Locked (Click-Through)"
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor("#451A03"))
                cornerRadius = dp(16f).toFloat()
                setStroke(dp(1.2f), Color.parseColor("#F59E0B"))
            }
        }
    }

    private fun addNode(kind: NodeKind, linkToWatcher: OverlayNode? = null): OverlayNode {
        val metrics = ScreenUtils.getRealScreenMetrics(this)
        val palette = listOf("#22D3EE", "#A855F7", "#F59E0B", "#22C55E", "#EC4899")

        val node = if (kind == NodeKind.WATCH_ZONE) {
            val n = ProfileStore.nextWatcherNumber(this)
            val color = palette[(n - 1) % palette.size]
            val offset = ((n - 1) % 4) * 50 - 40
            OverlayNode(
                name = "Watch $n",
                kind = NodeKind.WATCH_ZONE,
                colorHex = color,
                x = metrics.widthPx / 2 + offset,
                y = (metrics.heightPx * 0.40f).toInt() + offset,
                radiusPx = 115,
                intervalMs = 100,
                pixelTolerance = 25,
                changeThresholdPercent = 10.0,
                cooldownMs = 600
            )
        } else {
            val n = ProfileStore.nextClickerNumber(this)
            val offset = ((n - 1) % 4) * 85 - 70
            val defaultX = linkToWatcher?.let {
                (it.x + if (n % 2 == 0) 200 else -160).coerceIn(90, metrics.widthPx - 90)
            } ?: (metrics.widthPx / 2 + offset)
            val defaultY = linkToWatcher?.let {
                (it.y + it.radiusPx + 170 + (it.linkedClickers.size * 70)).coerceIn(140, metrics.heightPx - 160)
            } ?: ((metrics.heightPx * 0.56f).toInt() + offset)

            OverlayNode(
                name = "Click $n",
                kind = NodeKind.AUTO_CLICK,
                colorHex = linkToWatcher?.colorHex ?: "#22C55E",
                x = defaultX,
                y = defaultY,
                autoRepeatOnTimer = linkToWatcher == null,
                intervalMs = 500
            )
        }

        if (!isEditMode) setEditMode(true)
        ProfileStore.addNode(this, node)

        if (linkToWatcher != null && node.isClicker) {
            val defaultDelay = if (linkToWatcher.linkedClickers.isEmpty()) 0 else 220
            linkToWatcher.setLinked(node.id, true, defaultDelay)
            ProfileStore.save(this)
            selectedNodeId = linkToWatcher.id
            showInspector(linkToWatcher)
        } else {
            selectedNodeId = node.id
            showInspector(node)
        }
        return node
    }

    private fun syncNodeViews() {
        val profile = ProfileStore.get(this)
        val currentIds = profile.nodes.map { it.id }.toSet()

        val stale = nodeViews.keys.filter { it !in currentIds }
        stale.forEach { id ->
            nodeViews.remove(id)?.let { runCatching { wm.removeView(it) } }
        }

        for (node in profile.nodes) {
            val view = nodeViews.getOrPut(node.id) {
                val created = NodeOverlayView(
                    context = this,
                    node = node,
                    onMoved = { nx, ny ->
                        node.x = nx
                        node.y = ny
                        updateSingleNodeLayout(node.id)
                        updateConnectorOverlay()
                        ProfileStore.save(this, notify = false)
                    },
                    onResized = { newR ->
                        node.radiusPx = newR
                        updateSingleNodeLayout(node.id)
                        updateConnectorOverlay()
                        ProfileStore.save(this, notify = false)
                    },
                    onTapped = {
                        selectedNodeId = if (selectedNodeId == node.id && inspectorOverlay != null) {
                            removeInspector()
                            null
                        } else {
                            showInspector(node)
                            node.id
                        }
                        refreshAllNodeVisuals()
                    }
                )
                wm.addView(created, buildNodeLayoutParams(node))
                created
            }
            applyMetadataToView(view, node, profile)
            runCatching { wm.updateViewLayout(view, buildNodeLayoutParams(node)) }
            view.invalidate()
        }

        controlPill?.let { pill ->
            controlParams?.let { params -> runCatching { wm.updateViewLayout(pill, params) } }
        }
        updateConnectorOverlay()
    }

    private fun applyMetadataToView(view: NodeOverlayView, node: OverlayNode, profile: com.overlaycontrol.app.model.AppProfile) {
        view.isEditMode = isEditMode
        view.isEngineRunning = coordinator.isRunning
        view.isSelectedNode = selectedNodeId == node.id
        view.showLabels = profile.showLabels
        view.parentAlphaBackup = profile.overlayOpacity
        view.shortCode = profile.shortCode(node)

        val sel = selectedNodeId
        if (node.isWatchZone) {
            val linked = profile.linkedTargetsFor(node)
            val controllers = profile.controllersOf(node.id)
            view.linkAccentColorHex = null
            view.centerBadgeText = ""
            view.linkSummaryBadge = when {
                linked.isNotEmpty() -> "→ ${linked.joinToString(",") { profile.shortCode(it.second) }}"
                node.tapCenterIfNoLinks -> "→ center"
                else -> "no links"
            }
            view.isRelatedToSelection = sel == null || sel == node.id ||
                linked.any { it.second.id == sel } ||
                controllers.any { it.first.id == sel }
        } else {
            val controllers = profile.controllersOf(node.id)
            val outgoing = profile.linkedTargetsFor(node)
            if (controllers.isNotEmpty()) {
                val (firstCtrl, stepNum) = controllers.first()
                view.linkAccentColorHex = firstCtrl.colorHex
                view.centerBadgeText = "#$stepNum"
                val inTag = controllers.joinToString(",") { (src, s) -> "${profile.shortCode(src)}#$s" }
                val outTag = if (outgoing.isNotEmpty()) "→${outgoing.joinToString(",") { profile.shortCode(it.second) }}" else ""
                view.linkSummaryBadge = if (outTag.isNotEmpty()) "$inTag $outTag" else inTag
            } else {
                view.linkAccentColorHex = null
                view.centerBadgeText = profile.shortCode(node)
                view.linkSummaryBadge = when {
                    outgoing.isNotEmpty() -> "→ ${outgoing.joinToString(",") { profile.shortCode(it.second) }}"
                    node.autoRepeatOnTimer -> "timer"
                    else -> "unlinked"
                }
            }
            view.isRelatedToSelection = sel == null || sel == node.id ||
                controllers.any { it.first.id == sel } ||
                outgoing.any { it.second.id == sel }
        }
    }

    private fun buildNodeLayoutParams(node: OverlayNode): WindowManager.LayoutParams {
        val widthPx = if (node.isWatchZone) (node.radiusPx + 62) * 2 else 220
        val heightPx = if (node.isWatchZone) (node.radiusPx + 62) * 2 else 184
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!isEditMode) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        // Android's InputDispatcher blocks untrusted/injected touches whenever stacked
        // FLAG_NOT_TOUCHABLE overlays exceed combined opacity 0.80 (e.g. 0.80 + 0.80 = 0.96).
        // Keeping LayoutParams.alpha <= 0.48 while locked ensures even two overlapping pins
        // stay at 1 - (1 - 0.48)^2 = 0.73 <= 0.80 so every single tap goes through!
        val userOpacity = ProfileStore.get(this).overlayOpacity
        val winAlpha = if (isEditMode) 1.0f else minOf(userOpacity, 0.48f)

        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = node.x - widthPx / 2
            y = node.y - heightPx / 2
            alpha = winAlpha
            applyCutoutMode(this)
        }
    }

    private fun updateSingleNodeLayout(nodeId: String) {
        val node = ProfileStore.findNode(this, nodeId) ?: return
        nodeViews[nodeId]?.let { v ->
            runCatching { wm.updateViewLayout(v, buildNodeLayoutParams(node)) }
            v.invalidate()
        }
    }

    private fun refreshAllNodeVisuals() {
        val profile = ProfileStore.get(this)
        nodeViews.forEach { (id, view) ->
            val node = profile.nodes.firstOrNull { it.id == id } ?: return@forEach
            applyMetadataToView(view, node, profile)
            view.invalidate()
        }
        updateConnectorOverlay()

        val sel = selectedNodeId?.let { ProfileStore.findNode(this, it) }
        if (sel != null && sel.isWatchZone) {
            inspectorChangeBar?.progress = sel.liveChangePercent.toInt().coerceIn(0, 100)
            inspectorChangeText?.text = "Live Δ ${String.format("%.1f", sel.liveChangePercent)}%  •  Triggers at ${OverlayNode.formatPct(sel.changeThresholdPercent)}%"
        }
    }

    private fun updateConnectorOverlay() {
        val profile = ProfileStore.get(this)
        val view = connectorView ?: return
        // Hide the fullscreen connector layer while locked/running so it NEVER stacks
        // obscuring opacity under injected taps!
        if (!isEditMode) {
            view.visibility = View.GONE
            return
        }
        view.visibility = View.VISIBLE
        view.updateData(profile, selectedNodeId, profile.showConnectors, profile.overlayOpacity)
    }

    private fun removeAllNodeViews() {
        nodeViews.values.forEach { runCatching { wm.removeView(it) } }
        nodeViews.clear()
    }

    private fun showInspector(node: OverlayNode) {
        removeInspector()
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        val profile = ProfileStore.get(this)
        val code = profile.shortCode(node)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FC161B22"))
                cornerRadius = dp(16f).toFloat()
                setStroke(dp(1.4f), Color.parseColor(node.colorHex))
            }
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = if (node.isWatchZone) "$code · ${node.name}  (Pixel Watcher)" else "$code · ${node.name}  (Clicker)"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 14.5f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeSmallButton("Done") {
            removeInspector()
            selectedNodeId = null
            refreshAllNodeVisuals()
        })
        card.addView(header)

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        card.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(330f)
        ).apply { topMargin = dp(6f) })

        if (node.isWatchZone) {
            buildWatcherInspector(content, node, profile)
        } else {
            buildClickerInspector(content, node, profile)
        }

        // Action Row
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8f), 0, 0)
        }
        if (node.isWatchZone) {
            actions.addView(makeSmallButton("Snapshot") { coordinator.captureBaseline(node) })
            actions.addView(makeSmallButton("Test Chain", bgHex = "#155E75") { runTestWithTouchThrough(node) })
        } else {
            val testLabel = if (node.linkedClickers.isNotEmpty()) "Test Chain" else "Test Tap"
            actions.addView(makeSmallButton(testLabel, bgHex = "#155E75") { runTestWithTouchThrough(node) })
        }
        actions.addView(makeSmallButton("Delete", bgHex = "#7F1D1D") {
            coordinator.clearBaseline(node.id)
            ProfileStore.removeNode(this, node.id)
            selectedNodeId = null
            removeInspector()
        })
        card.addView(actions)

        val params = WindowManager.LayoutParams(
            ScreenUtils.getRealScreenMetrics(this).widthPx - dp(20f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(18f)
            applyCutoutMode(this)
        }

        inspectorOverlay = card
        wm.addView(card, params)
    }

    private fun buildWatcherInspector(
        content: LinearLayout,
        watcher: OverlayNode,
        profile: com.overlaycontrol.app.model.AppProfile
    ) {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }

        // Position readout
        content.addView(TextView(this).apply {
            text = "Center: X = ${watcher.x} px,  Y = ${watcher.y} px  •  Radius: ${watcher.radiusPx} px"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            setPadding(dp(2f), 0, 0, dp(6f))
        })

        // 1. CONNECTED TARGETS CHECKLIST (Clickers AND other Watchers!)
        buildOutgoingLinksSection(content, watcher, profile, "WHICH CLICKERS / WATCHERS DOES THIS TRIGGER?")

        // 2. TRIGGER % & DETECTION MODE (Snapshot | Motion | Color Shade)
        val detectBox = makeSectionBox(content, "HOW & WHEN TO TRIGGER")
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6f))
        }
        val modeItems = listOf(
            DetectionMode.BASELINE_CHANGE to "Snapshot",
            DetectionMode.FRAME_TO_FRAME to "Motion",
            DetectionMode.COLOR_MATCH to "Color Shade"
        )
        for ((mode, label) in modeItems) {
            val active = watcher.detectionMode == mode
            val btn = makeSmallButton(label, bgHex = if (active) "#155E75" else "#212834") {
                watcher.detectionMode = mode
                ProfileStore.save(this@OverlayControllerService, notify = false)
                refreshAllNodeVisuals()
                showInspector(watcher)
            }
            btn.layoutParams = LinearLayout.LayoutParams(0, dp(32f), 1f).apply {
                marginStart = dp(2f); marginEnd = dp(2f)
            }
            modeRow.addView(btn)
        }
        detectBox.addView(modeRow)

        val changeLabel = TextView(this).apply {
            val verb = if (watcher.detectionMode == DetectionMode.COLOR_MATCH) "Match" else "Live Δ"
            text = "$verb ${String.format("%.1f", watcher.liveChangePercent)}%  •  Triggers at ${OverlayNode.formatPct(watcher.changeThresholdPercent)}%"
            setTextColor(Color.parseColor("#22D3EE"))
            textSize = 12f
            paint.isFakeBoldText = true
        }
        val changeBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = watcher.liveChangePercent.toInt().coerceIn(0, 100)
        }
        inspectorChangeText = changeLabel
        inspectorChangeBar = changeBar
        detectBox.addView(changeLabel)
        detectBox.addView(changeBar)

        val helperText = TextView(this).apply {
            text = OverlayNode.describeThresholdPct(watcher.changeThresholdPercent, watcher.detectionMode, watcher.useShapeMask)
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(0, dp(4f), 0, dp(2f))
        }
        detectBox.addView(TextView(this).apply {
            text = "● Gray: Paused   ● Cyan: Watching   ● Amber: Near/Cool   ● Green: Triggered!"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 10.5f
            setPadding(0, dp(4f), 0, dp(2f))
        })
        val pctLabel = TextView(this).apply {
            text = "Trigger %: ${OverlayNode.formatPct(watcher.changeThresholdPercent)}%"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12.5f
            paint.isFakeBoldText = true
            setPadding(0, dp(4f), 0, 0)
        }
        val pctSeek = SeekBar(this).apply {
            max = 199
            progress = ((watcher.changeThresholdPercent * 2.0).toInt() - 1).coerceIn(0, 199)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    val actual = (value + 1) * 0.5
                    pctLabel.text = "Trigger %: ${OverlayNode.formatPct(actual)}%"
                    helperText.text = OverlayNode.describeThresholdPct(actual, watcher.detectionMode, watcher.useShapeMask)
                    if (fromUser) {
                        watcher.changeThresholdPercent = actual
                        refreshAllNodeVisuals()
                        ProfileStore.save(this@OverlayControllerService, notify = false)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        detectBox.addView(pctLabel)
        detectBox.addView(pctSeek)
        detectBox.addView(helperText)

        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2f), 0, dp(4f))
        }
        for (preset in listOf(2.0, 5.0, 10.0, 25.0, 50.0)) {
            val btn = makeSmallButton("${preset.toInt()}%") {
                watcher.changeThresholdPercent = preset
                pctSeek.progress = ((preset * 2.0).toInt() - 1).coerceIn(0, 199)
                pctLabel.text = "Trigger %: ${OverlayNode.formatPct(preset)}%"
                helperText.text = OverlayNode.describeThresholdPct(preset, watcher.detectionMode, watcher.useShapeMask)
                refreshAllNodeVisuals()
                ProfileStore.save(this@OverlayControllerService, notify = false)
            }
            btn.layoutParams = LinearLayout.LayoutParams(0, dp(32f), 1f).apply {
                marginStart = dp(2f); marginEnd = dp(2f)
            }
            presetRow.addView(btn)
        }
        detectBox.addView(presetRow)

        // Color Shade Match controls (works for ANY shade: blue, white, red, green, gold, purple, cyan, orange, or eyedropper!)
        if (watcher.detectionMode == DetectionMode.COLOR_MATCH) {
            val colorTitle = TextView(this).apply {
                text = "Target Shade: ${watcher.targetColorHex}"
                setTextColor(Color.parseColor("#E6EDF3"))
                textSize = 11.5f
                paint.isFakeBoldText = true
                setPadding(0, dp(6f), 0, dp(4f))
            }
            detectBox.addView(colorTitle)

            // 2 rows of 4 vivid color swatches
            val chunks = OverlayNode.COLOR_PRESETS.chunked(4)
            for (chunk in chunks) {
                val swatchRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(4f))
                }
                for ((name, hex) in chunk) {
                    val isSelected = watcher.targetColorHex.equals(hex, ignoreCase = true)
                    val swatch = TextView(this).apply {
                        text = name
                        textSize = 10.5f
                        paint.isFakeBoldText = true
                        gravity = Gravity.CENTER
                        setTextColor(if (hex == "#F5F5F5" || hex == "#FACC15" || hex == "#22D3EE") Color.BLACK else Color.WHITE)
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(hex))
                            cornerRadius = dp(7f).toFloat()
                            setStroke(dp(if (isSelected) 2.5f else 1f), if (isSelected) Color.WHITE else Color.parseColor("#334155"))
                        }
                        layoutParams = LinearLayout.LayoutParams(0, dp(30f), 1f).apply {
                            marginStart = dp(2f); marginEnd = dp(2f)
                        }
                        setOnClickListener {
                            watcher.targetColorHex = hex
                            ProfileStore.save(this@OverlayControllerService, notify = false)
                            showInspector(watcher)
                        }
                    }
                    swatchRow.addView(swatch)
                }
                detectBox.addView(swatchRow)
            }

            detectBox.addView(makeSmallButton("🎯 Pick Color From Inside Circle", bgHex = "#155E75") {
                requestOneShotCapture(watcher, pickColor = true)
            })

            addSliderRow(detectBox, "Shade Tolerance (higher = wider shade range)", watcher.shadeTolerance, 10, 120, "") { v ->
                watcher.shadeTolerance = v
                ProfileStore.save(this, notify = false)
            }
        } else {
            addSliderRow(detectBox, "Color Sensitivity (higher = ignores subtle noise)", watcher.pixelTolerance, 1, 150, "") { v ->
                watcher.pixelTolerance = v
                ProfileStore.save(this, notify = false)
            }
        }

        addSliderRow(detectBox, "Circle Radius", watcher.radiusPx, 24, 480, "px") { v ->
            watcher.radiusPx = v
            updateSingleNodeLayout(watcher.id)
            updateConnectorOverlay()
            ProfileStore.save(this, notify = false)
        }
        addTimeSliderRow(detectBox, "Cooldown (min wait before triggering again)", watcher.cooldownMs, 0) { v ->
            watcher.cooldownMs = v
            ProfileStore.save(this, notify = false)
        }

        if (watcher.detectionMode == DetectionMode.BASELINE_CHANGE) {
            detectBox.addView(CheckBox(this).apply {
                text = "Save new Snapshot automatically after triggering"
                isChecked = watcher.recaptureAfterTrigger
                textSize = 11.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                setOnCheckedChangeListener { _, checked ->
                    watcher.recaptureAfterTrigger = checked
                    ProfileStore.save(this@OverlayControllerService, notify = false)
                }
            })
        }

        // 3. AUTO SHAPE MASK (detects foreground path/icon inside circle and ignores background!)
        val shapeBox = makeSectionBox(content, "AUTO SHAPE MASK (IGNORE BACKGROUND)")
        val shapeStatus = if (watcher.useShapeMask && watcher.shapePointCount > 0) {
            "Shape locked: ${watcher.shapePointCount} pts (${String.format("%.0f", watcher.shapeCoveragePercent)}% of circle) • highlighted green!"
        } else if (watcher.useShapeMask) {
            "Enabled — tap 'Detect Shape' below (or it auto-detects on Start)."
        } else {
            "Automatically locks onto the icon/path inside the circle and ignores moving background pixels."
        }
        shapeBox.addView(TextView(this).apply {
            text = shapeStatus
            setTextColor(Color.parseColor(if (watcher.shapePointCount > 0 && watcher.useShapeMask) "#4ADE80" else "#94A3B8"))
            textSize = 11f
            setPadding(0, 0, 0, dp(6f))
        })

        val shapeBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        shapeBtnRow.addView(makeSmallButton("✨ Detect Shape", bgHex = "#166534") {
            requestOneShotCapture(watcher, pickColor = false)
        })
        if (watcher.useShapeMask || watcher.shapePointCount > 0) {
            shapeBtnRow.addView(makeSmallButton("⇄ Invert", bgHex = "#155E75") {
                coordinator.invertShapeMask(watcher)
                refreshAllNodeVisuals()
                showInspector(watcher)
            })
            shapeBtnRow.addView(makeSmallButton("Clear", bgHex = "#7F1D1D") {
                coordinator.clearShapeMask(watcher)
                ProfileStore.save(this@OverlayControllerService, notify = false)
                showInspector(watcher)
            })
        }
        shapeBox.addView(shapeBtnRow)

        addSliderRow(shapeBox, "Shape Sensitivity (higher = catches softer edges)", watcher.shapeSensitivity, 10, 100, "") { v ->
            watcher.shapeSensitivity = v
            ProfileStore.save(this, notify = false)
        }
    }

    private fun buildOutgoingLinksSection(
        content: LinearLayout,
        source: OverlayNode,
        profile: com.overlaycontrol.app.model.AppProfile,
        sectionTitle: String
    ) {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        val linksBox = makeSectionBox(content, sectionTitle)

        // Source-level Automatic (0ms) vs Delayed outgoing trigger timing
        val trigTimingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4f))
        }
        trigTimingRow.addView(TextView(this).apply {
            text = if (source.triggerDelayMs == 0) "Trigger Timing: Automatic (0ms)" else "Trigger Timing: Delayed (${source.triggerDelayMs}ms)"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        trigTimingRow.addView(makeSmallButton(
            "Auto",
            bgHex = if (source.triggerDelayMs == 0) "#166534" else "#212834"
        ) {
            source.triggerDelayMs = 0
            ProfileStore.save(this@OverlayControllerService, notify = false)
            showInspector(source)
        })
        trigTimingRow.addView(makeSmallButton(
            "Delay",
            bgHex = if (source.triggerDelayMs > 0) "#155E75" else "#212834"
        ) {
            if (source.triggerDelayMs == 0) source.triggerDelayMs = 300
            ProfileStore.save(this@OverlayControllerService, notify = false)
            showInspector(source)
        })
        linksBox.addView(trigTimingRow)

        if (source.triggerDelayMs > 0) {
            addTimeSliderRow(linksBox, "Delay before triggering links", source.triggerDelayMs, 0) { v ->
                source.triggerDelayMs = v
                ProfileStore.save(this@OverlayControllerService, notify = false)
            }
        }

        val addLinkedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
        }
        addLinkedRow.addView(TextView(this).apply {
            text = "Check targets to trigger in order (#1 → #2):"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        addLinkedRow.addView(makeSmallButton("+ New Clicker", bgHex = "#166534") {
            addNode(NodeKind.AUTO_CLICK, linkToWatcher = source)
        })
        linksBox.addView(addLinkedRow)

        val candidates = profile.nodes.filter { it.id != source.id }
        if (candidates.isEmpty()) {
            linksBox.addView(TextView(this).apply {
                text = "No other clickers or watchers yet — tap '+ New Clicker' to create and chain one."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11.5f
                setPadding(0, dp(2f), 0, dp(4f))
            })
        } else {
            val linkedIds = source.linkedClickers.map { it.clickerId }
            val ordered = linkedIds.mapNotNull { id -> candidates.firstOrNull { it.id == id } } +
                candidates.filter { it.id !in linkedIds }

            for (target in ordered) {
                val link = source.linkOf(target.id)
                val isLinked = link != null
                val stepNum = if (isLinked) source.linkedClickers.indexOfFirst { it.clickerId == target.id } + 1 else 0
                val tCode = profile.shortCode(target)
                val kindTag = if (target.isWatchZone) "Watcher" else "Clicker"

                val itemCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (isLinked) "#182736" else "#161B22"))
                        cornerRadius = dp(8f).toFloat()
                        if (isLinked) setStroke(dp(1f), Color.parseColor(if (source.isClicker) "#A78BFA" else "#22D3EE"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4f) }
                }

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(CheckBox(this).apply {
                    text = if (isLinked) "#$stepNum  $tCode · ${target.name} ($kindTag)" else "$tCode · ${target.name} ($kindTag)"
                    isChecked = isLinked
                    textSize = 11.5f
                    setTextColor(Color.parseColor(if (isLinked) "#E6EDF3" else "#94A3B8"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) {
                            val defaultDelay = if (source.linkedClickers.isEmpty()) 0 else 250
                            source.setLinked(target.id, true, defaultDelay)
                            if (target.isClicker) target.autoRepeatOnTimer = false
                        } else {
                            source.setLinked(target.id, false)
                        }
                        ProfileStore.save(this@OverlayControllerService)
                        showInspector(source)
                    }
                })

                if (isLinked) {
                    row.addView(makeSmallButton("▲") {
                        if (source.moveLinkUp(target.id)) {
                            ProfileStore.save(this@OverlayControllerService)
                            showInspector(source)
                        }
                    })
                    row.addView(makeSmallButton("▼") {
                        if (source.moveLinkDown(target.id)) {
                            ProfileStore.save(this@OverlayControllerService)
                            showInspector(source)
                        }
                    })
                }
                itemCard.addView(row)

                if (link != null) {
                    val delayPrompt = if (stepNum == 1) "Wait after ${profile.shortCode(source)}" else "Wait after #${stepNum - 1}"
                    addTimeSliderRow(itemCard, delayPrompt, link.delayBeforeMs, 0) { v ->
                        link.delayBeforeMs = v
                        updateConnectorOverlay()
                        ProfileStore.save(this@OverlayControllerService, notify = false)
                    }
                    // Quick delay presets covering both ms & seconds
                    val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    for ((lbl, ms) in listOf("0ms" to 0, "500ms" to 500, "1s" to 1000, "3s" to 3000, "10s" to 10000)) {
                        val pBtn = makeSmallButton(lbl, bgHex = if (link.delayBeforeMs == ms) "#155E75" else "#212834") {
                            link.delayBeforeMs = ms
                            updateConnectorOverlay()
                            ProfileStore.save(this@OverlayControllerService, notify = false)
                            showInspector(source)
                        }
                        pBtn.layoutParams = LinearLayout.LayoutParams(0, dp(26f), 1f).apply {
                            marginStart = dp(1f); marginEnd = dp(1f)
                        }
                        pBtn.textSize = 10f
                        presetRow.addView(pBtn)
                    }
                    itemCard.addView(presetRow)
                }
                linksBox.addView(itemCard)
            }
        }

        if (source.isWatchZone && source.linkedClickers.isEmpty()) {
            linksBox.addView(CheckBox(this).apply {
                text = "Tap inside this Watcher's center when no links are checked"
                isChecked = source.tapCenterIfNoLinks
                textSize = 11.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                setOnCheckedChangeListener { _, checked ->
                    source.tapCenterIfNoLinks = checked
                    refreshAllNodeVisuals()
                    ProfileStore.save(this@OverlayControllerService, notify = false)
                }
            })
        }
    }

    private fun buildClickerInspector(
        content: LinearLayout,
        clicker: OverlayNode,
        profile: com.overlaycontrol.app.model.AppProfile
    ) {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        val controllers = profile.controllersOf(clicker.id)

        // Prominent live X-Y screen coordinates label
        val coordBox = makeSectionBox(content, "SCREEN COORDINATES")
        coordBox.addView(TextView(this).apply {
            text = "X = ${clicker.x} px    •    Y = ${clicker.y} px"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 14f
            paint.isFakeBoldText = true
        })
        coordBox.addView(TextView(this).apply {
            text = if (controllers.isNotEmpty()) {
                "Triggered by: " + controllers.joinToString(", ") { (src, s) -> "${profile.shortCode(src)} · ${src.name} (#$s)" }
            } else {
                "Not triggered by another Watcher/Clicker yet."
            }
            setTextColor(Color.parseColor(if (controllers.isNotEmpty()) "#4ADE80" else "#94A3B8"))
            textSize = 11.5f
            setPadding(0, dp(3f), 0, 0)
        })

        // Outgoing Clicker -> Clicker / Watcher links checklist!
        buildOutgoingLinksSection(content, clicker, profile, "CHAIN: TRIGGER OTHER CLICKERS / WATCHERS")

        val modeBox = makeSectionBox(content, "CLICKER SETTINGS")
        val timerCheck = CheckBox(this).apply {
            text = "Auto-repeat on a timer (independent of triggers)"
            isChecked = clicker.autoRepeatOnTimer
            textSize = 12f
            setTextColor(Color.parseColor("#E6EDF3"))
            setOnCheckedChangeListener { _, checked ->
                clicker.autoRepeatOnTimer = checked
                ProfileStore.save(this@OverlayControllerService)
                showInspector(clicker)
            }
        }
        modeBox.addView(timerCheck)

        if (clicker.autoRepeatOnTimer) {
            addTimeSliderRow(modeBox, "Tap every", clicker.intervalMs, 50) { v ->
                clicker.intervalMs = v
                ProfileStore.save(this, notify = false)
            }
            addSliderRow(modeBox, "Max Taps (0 = forever)", clicker.maxClicks, 0, 500, "") { v ->
                clicker.maxClicks = v
                ProfileStore.save(this, notify = false)
            }
        }

        modeBox.addView(CheckBox(this).apply {
            text = "Double tap"
            isChecked = clicker.doubleTap
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setOnCheckedChangeListener { _, checked ->
                clicker.doubleTap = checked
                ProfileStore.save(this@OverlayControllerService, notify = false)
            }
        })
        addSliderRow(modeBox, "Random Position Jitter", clicker.positionJitterPx, 0, 60, "px") { v ->
            clicker.positionJitterPx = v
            ProfileStore.save(this, notify = false)
        }
    }

    private fun makeSectionBox(parent: LinearLayout, title: String): LinearLayout {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F141B"))
                cornerRadius = dp(10f).toFloat()
                setStroke(dp(1f), Color.parseColor("#273142"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
        }
        box.addView(TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#22D3EE"))
            textSize = 10.5f
            paint.isFakeBoldText = true
            letterSpacing = 0.05f
            setPadding(0, 0, 0, dp(4f))
        })
        parent.addView(box)
        return box
    }

    /**
     * Time slider supporting switchable units:
     *  - Milliseconds (ms): minMs .. 3000 ms (10 ms steps)
     *  - Seconds (s):       minMs .. 15.0 s  (0.1 s steps)
     */
    private fun addTimeSliderRow(
        parent: LinearLayout,
        label: String,
        initialMs: Int,
        minMs: Int,
        onChange: (Int) -> Unit
    ) {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        var currentMs = initialMs.coerceIn(minMs, 15_000)
        var useSeconds = currentMs > 3000

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5f), 0, 0)
        }
        val text = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun formatCurrent(): String = if (useSeconds) {
            "$label: ${String.format("%.1f", currentMs / 1000.0)} s"
        } else {
            "$label: $currentMs ms"
        }
        text.text = formatCurrent()

        val seek = SeekBar(this)
        lateinit var msBtn: Button
        lateinit var secBtn: Button

        fun applyUnitUi() {
            val activeBg = "#155E75"
            val idleBg = "#212834"
            msBtn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (!useSeconds) activeBg else idleBg))
                cornerRadius = dp(6f).toFloat()
            }
            secBtn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (useSeconds) activeBg else idleBg))
                cornerRadius = dp(6f).toFloat()
            }
            if (useSeconds) {
                val minTenths = (minMs / 100).coerceAtLeast(0)
                val maxTenths = 150 // 15.0 seconds
                seek.max = (maxTenths - minTenths).coerceAtLeast(1)
                val curTenths = ((currentMs + 50) / 100).coerceIn(minTenths, maxTenths)
                seek.progress = curTenths - minTenths
            } else {
                val clamped = currentMs.coerceIn(minMs, 3000)
                val step = 10
                val minSteps = minMs / step
                val maxSteps = 3000 / step
                seek.max = (maxSteps - minSteps).coerceAtLeast(1)
                seek.progress = ((clamped / step) - minSteps).coerceIn(0, seek.max)
            }
            text.text = formatCurrent()
        }

        msBtn = makeSmallButton("ms") {
            if (useSeconds) {
                useSeconds = false
                currentMs = currentMs.coerceIn(minMs, 3000)
                applyUnitUi()
                onChange(currentMs)
            }
        }.apply {
            textSize = 10f
            setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(24f)).apply {
                marginEnd = dp(3f)
            }
        }
        secBtn = makeSmallButton("sec") {
            if (!useSeconds) {
                useSeconds = true
                // Round smoothly to nearest 0.1 s when switching to seconds
                currentMs = (((currentMs + 50) / 100) * 100).coerceIn(minMs, 15_000)
                applyUnitUi()
                onChange(currentMs)
            }
        }.apply {
            textSize = 10f
            setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(24f))
        }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                currentMs = if (useSeconds) {
                    val minTenths = (minMs / 100).coerceAtLeast(0)
                    (minTenths + value) * 100
                } else {
                    val minSteps = minMs / 10
                    (minSteps + value) * 10
                }.coerceIn(minMs, 15_000)
                text.text = formatCurrent()
                onChange(currentMs)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        row.addView(text)
        row.addView(msBtn)
        row.addView(secBtn)
        parent.addView(row)
        parent.addView(seek)
        applyUnitUi()
    }

    private fun addSliderRow(
        parent: LinearLayout,
        label: String,
        initial: Int,
        min: Int,
        max: Int,
        unit: String,
        onChange: (Int) -> Unit
    ) {
        val text = TextView(this).apply {
            text = "$label: $initial$unit"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            setPadding(0, ScreenUtils.dpToPx(this@OverlayControllerService, 5f), 0, 0)
        }
        val seek = SeekBar(this).apply {
            this.max = (max - min).coerceAtLeast(1)
            progress = (initial - min).coerceIn(0, this.max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    val actual = min + value
                    text.text = "$label: $actual$unit"
                    if (fromUser) onChange(actual)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        parent.addView(text)
        parent.addView(seek)
    }

    private fun makeSmallButton(text: String, bgHex: String = "#212834", onClick: () -> Unit): Button {
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        return Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 11.5f
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(8f).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32f)
            ).apply {
                marginStart = dp(3f)
                marginEnd = dp(3f)
            }
            setOnClickListener { onClick() }
        }
    }

    /**
     * Temporarily sets all overlay pins touch-through during Test Links / Test Tap so
     * simulated Accessibility taps pass straight through to the app underneath.
     */
    private fun runTestWithTouchThrough(node: OverlayNode) {
        val profile = ProfileStore.get(this)
        val totalWaitMs = estimateChainDurationMs(profile, node, mutableSetOf(node.id), 0) + 600L

        val wasEdit = isEditMode
        if (wasEdit) {
            setNodeViewsTouchable(touchable = false)
            removeInspector()
        }
        controlPill?.postDelayed({
            coordinator.testNode(node)
        }, 120L)
        if (wasEdit) {
            controlPill?.postDelayed({
                setNodeViewsTouchable(touchable = true)
            }, totalWaitMs.coerceAtLeast(650L))
        }
    }

    private fun estimateChainDurationMs(
        profile: com.overlaycontrol.app.model.AppProfile,
        source: OverlayNode,
        visited: MutableSet<String>,
        depth: Int
    ): Long {
        if (depth >= 16) return 0L
        var elapsed = source.triggerDelayMs.toLong()
        var maxBranch = elapsed
        val targets = profile.linkedTargetsFor(source)
        for ((idx, pair) in targets.withIndex()) {
            val (link, target) = pair
            if (target.id in visited) continue
            val wait = if (idx > 0 && link.delayBeforeMs == 0) 60L else link.delayBeforeMs.toLong()
            elapsed += wait
            visited.add(target.id)
            val sub = estimateChainDurationMs(profile, target, visited, depth + 1)
            maxBranch = maxOf(maxBranch, elapsed + sub + if (target.doubleTap) 180L else 120L)
        }
        return maxBranch
    }

    private fun setNodeViewsTouchable(touchable: Boolean) {
        val profile = ProfileStore.get(this)
        // Also hide/show the fullscreen connector layer during temporary touch-through tests
        connectorView?.visibility = if (touchable && isEditMode) View.VISIBLE else View.GONE
        for (n in profile.nodes) {
            val view = nodeViews[n.id] ?: continue
            val isPassThrough = !(touchable && isEditMode)
            val params = buildNodeLayoutParams(n).apply {
                flags = if (isPassThrough) {
                    flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                alpha = if (isPassThrough) minOf(profile.overlayOpacity, 0.48f) else 1.0f
            }
            runCatching { wm.updateViewLayout(view, params) }
        }
    }

    private fun requestOneShotCapture(watcher: OverlayNode, pickColor: Boolean) {
        if (coordinator.hasActiveCapture()) {
            if (pickColor) coordinator.pickColorFromLatestFrame(watcher)
            else coordinator.detectShapeFromLatestFrame(watcher)
            ProfileStore.save(this, notify = false)
            refreshAllNodeVisuals()
            showInspector(watcher)
            return
        }
        // Temporarily hide inspector so the consent screen & sampled pixels underneath are clean
        removeInspector()
        val intent = Intent(this, ProjectionPermissionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(
                ProjectionPermissionActivity.EXTRA_MODE,
                if (pickColor) ProjectionPermissionActivity.MODE_PICK_COLOR else ProjectionPermissionActivity.MODE_DETECT_SHAPE
            )
            putExtra(ProjectionPermissionActivity.EXTRA_NODE_ID, watcher.id)
        }
        startActivity(intent)
    }

    /**
     * Brings a node's overlay window to the top of the WindowManager z-order so even
     * overlapping Watchers/Clickers can be selected and dragged directly afterward.
     */
    private fun bringNodeToFront(node: OverlayNode) {
        val existing = nodeViews[node.id] ?: return
        runCatching {
            wm.removeView(existing)
            wm.addView(existing, buildNodeLayoutParams(node))
        }
        // Keep the floating control pill above all node overlays
        controlPill?.let { pill ->
            controlParams?.let { params -> runCatching { wm.updateViewLayout(pill, params) } }
        }
    }

    /**
     * Dropdown list of every Watcher & Clicker so users can select, bring to front, and edit
     * any node — especially useful when a Watcher and Clicker sit directly on top of each other.
     */
    private fun showFloatingAssetsPanel() {
        removeInspector()
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        val profile = ProfileStore.get(this)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FC161B22"))
                cornerRadius = dp(16f).toFloat()
                setStroke(dp(1.4f), Color.parseColor("#38BDF8"))
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "All Assets (${profile.watchers.size}W • ${profile.clickers.size}C)"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 15f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeSmallButton("Done") { removeInspector() })
        card.addView(header)

        card.addView(TextView(this).apply {
            text = "Tap any item to bring it to the front and open its settings:"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 11f
            setPadding(0, dp(2f), 0, dp(8f))
        })

        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        card.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(260f)
        ))

        val ordered = profile.watchers + profile.clickers

        // --- Learned Visual Actions Section ---
        val visualRules = VisualRuleStore.getAll(this)
        val vHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2f), 0, dp(4f))
        }
        vHeader.addView(TextView(this).apply {
            text = "VISUAL ACTIONS (${visualRules.size})"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (coordinator.lastMatchedRuleId != null) {
            vHeader.addView(makeSmallButton("✗ Not This", bgHex = "#7F1D1D") {
                coordinator.ignoreLastVisualMatch()
                showFloatingAssetsPanel()
            })
        }
        vHeader.addView(makeSmallButton("📸 Teach", bgHex = "#155E75") {
            removeInspector()
            launchScreenshotTeach()
        })
        list.addView(vHeader)

        if (visualRules.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Tap 📸 Teach to screenshot a button and teach Tap / Hold / Slide."
                setTextColor(Color.parseColor("#64748B"))
                textSize = 11f
                setPadding(0, 0, 0, dp(8f))
            })
        } else {
            for (vr in visualRules) {
                val vrRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#182230"))
                        cornerRadius = dp(8f).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(5f) }
                }
                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val livePct = (vr.liveScore * 100).toInt()
                val scoreTxt = if (coordinator.isRunning && vr.enabled) " • $livePct%/${vr.thresholdPercent}%" else ""
                info.addView(TextView(this).apply {
                    text = "${vr.name} [${vr.actionType.badge}]" + if (!vr.enabled) " OFF" else ""
                    setTextColor(Color.parseColor(if (vr.enabled) "#E6EDF3" else "#64748B"))
                    textSize = 12f
                    paint.isFakeBoldText = true
                })
                info.addView(TextView(this).apply {
                    text = "${vr.positiveExamples.size} state(s) · ${vr.negativeExamples.size} neg$scoreTxt"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 10.5f
                })
                vrRow.addView(info)
                vrRow.addView(makeSmallButton(if (vr.enabled) "ON" else "OFF", bgHex = if (vr.enabled) "#166534" else "#334155") {
                    vr.enabled = !vr.enabled
                    VisualRuleStore.save(this, notify = true)
                    showFloatingAssetsPanel()
                })
                vrRow.addView(makeSmallButton("+State", bgHex = "#1E3A5F") {
                    removeInspector()
                    launchScreenshotTeach(VisualTeachActivity.MODE_ADD_POSITIVE, vr.id)
                })
                list.addView(vrRow)
            }
        }

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#2D3643"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1f)).apply {
                topMargin = dp(6f)
                bottomMargin = dp(8f)
            }
        }
        list.addView(divider)

        if (ordered.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No Watchers or Clickers yet. Use +W or +C below."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
                setPadding(0, dp(8f), 0, dp(8f))
            })
        } else {
            for (node in ordered) {
                val code = profile.shortCode(node)
                val isSelected = selectedNodeId == node.id
                val kindLabel = if (node.isWatchZone) "Watcher" else "Clicker"
                val detail = if (node.isWatchZone) {
                    val links = profile.linkedTargetsFor(node)
                    val outTxt = if (links.isNotEmpty()) "→ ${links.joinToString(",") { profile.shortCode(it.second) }}" else "→ center"
                    "(${node.x}, ${node.y}) • r=${node.radiusPx}px • $outTxt"
                } else {
                    val ctrls = profile.controllersOf(node.id)
                    val inTxt = if (ctrls.isNotEmpty()) "From ${ctrls.joinToString(",") { (s, idx) -> "${profile.shortCode(s)}#$idx" }}" else if (node.autoRepeatOnTimer) "Timer" else "Unlinked"
                    "(${node.x}, ${node.y}) • $inTxt"
                }

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10f), dp(8f), dp(8f), dp(8f))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (isSelected) "#1B2A3A" else "#1C222B"))
                        cornerRadius = dp(9f).toFloat()
                        if (isSelected) setStroke(dp(1.2f), Color.parseColor("#38BDF8"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6f) }
                    setOnClickListener {
                        if (!isEditMode) setEditMode(true)
                        selectedNodeId = node.id
                        bringNodeToFront(node)
                        refreshAllNodeVisuals()
                        showInspector(node)
                    }
                }

                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(if (!node.enabled) "#475569" else if (node.isWatchZone) "#22D3EE" else "#22C55E"))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(9f), dp(9f)).apply { marginEnd = dp(8f) }
                }
                row.addView(dot)

                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(TextView(this).apply {
                    text = "$code · ${node.name}  ($kindLabel)" + if (!node.enabled) " [OFF]" else ""
                    setTextColor(Color.parseColor(if (node.enabled) "#E6EDF3" else "#64748B"))
                    textSize = 13f
                    paint.isFakeBoldText = true
                })
                info.addView(TextView(this).apply {
                    text = detail
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11f
                })
                row.addView(info)

                row.addView(makeSmallButton("Edit", bgHex = "#155E75") {
                    if (!isEditMode) setEditMode(true)
                    selectedNodeId = node.id
                    bringNodeToFront(node)
                    refreshAllNodeVisuals()
                    showInspector(node)
                })
                list.addView(row)
            }
        }

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8f), 0, 0)
        }
        footer.addView(makeSmallButton("+ Watcher", bgHex = "#155E75") { addNode(NodeKind.WATCH_ZONE) })
        footer.addView(makeSmallButton("+ Clicker", bgHex = "#166534") { addNode(NodeKind.AUTO_CLICK) })
        card.addView(footer)

        val params = WindowManager.LayoutParams(
            ScreenUtils.getRealScreenMetrics(this).widthPx - dp(24f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(18f)
            applyCutoutMode(this)
        }

        inspectorOverlay = card
        wm.addView(card, params)
    }

    private fun showFloatingSetupsPanel() {
        removeInspector()
        val dp = { v: Float -> ScreenUtils.dpToPx(this, v) }
        val profile = ProfileStore.get(this)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FC161B22"))
                cornerRadius = dp(16f).toFloat()
                setStroke(dp(1.4f), Color.parseColor("#A78BFA"))
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Saved Setups"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 15f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeSmallButton("Done") { removeInspector() })
        card.addView(header)

        // Quick 1-tap Save Current (plus button to open app for custom naming)
        val saveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8f), 0, dp(8f))
        }
        saveRow.addView(makeSmallButton("💾 Save Current", bgHex = "#166534") {
            if (profile.nodes.isEmpty()) {
                Toast.makeText(this, "Add a Watcher or Clicker first.", Toast.LENGTH_SHORT).show()
                return@makeSmallButton
            }
            val nextNum = ProfileStore.getSavedSetups(this).size + 1
            val saved = ProfileStore.saveCurrentSetup(this, "Setup $nextNum")
            Toast.makeText(this, "Saved '${saved.name}'!", Toast.LENGTH_SHORT).show()
            showFloatingSetupsPanel()
        })
        saveRow.addView(makeSmallButton("Open App (Name/Rename)", bgHex = "#155E75") {
            removeInspector()
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        })
        card.addView(saveRow)

        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        card.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(220f)
        ))

        val setups = ProfileStore.getSavedSetups(this)
        if (setups.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No saved setups yet. Tap 'Save Current' above!"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
                setPadding(0, dp(8f), 0, dp(8f))
            })
        } else {
            for (s in setups) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8f), dp(6f), dp(6f), dp(6f))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1C222B"))
                        cornerRadius = dp(9f).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6f) }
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
                    text = "${s.watcherCount}W • ${s.clickerCount}C"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11f
                })
                row.addView(info)
                row.addView(makeSmallButton("Load", bgHex = "#155E75") {
                    ProfileStore.loadSetup(this, s.id)
                    Toast.makeText(this, "Loaded '${s.name}'!", Toast.LENGTH_SHORT).show()
                    removeInspector()
                })
                row.addView(makeSmallButton("×", bgHex = "#7F1D1D") {
                    ProfileStore.deleteSetup(this, s.id)
                    showFloatingSetupsPanel()
                })
                list.addView(row)
            }
        }

        val params = WindowManager.LayoutParams(
            ScreenUtils.getRealScreenMetrics(this).widthPx - dp(24f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(18f)
            applyCutoutMode(this)
        }

        inspectorOverlay = card
        wm.addView(card, params)
    }

    private fun removeInspector() {
        inspectorChangeBar = null
        inspectorChangeText = null
        inspectorOverlay?.let { runCatching { wm.removeView(it) } }
        inspectorOverlay = null
    }

    companion object {
        const val CHANNEL_ID = "overlay_control_channel"
        const val NOTIFICATION_ID = 4101
        const val ACTION_STOP_SERVICE = "com.overlaycontrol.automata.STOP_SERVICE"
        const val ACTION_START_WITH_PROJECTION = "com.overlaycontrol.automata.START_WITH_PROJECTION"
        const val ACTION_DETECT_SHAPE_WITH_PROJECTION = "com.overlaycontrol.automata.DETECT_SHAPE_WITH_PROJECTION"
        const val ACTION_PICK_COLOR_WITH_PROJECTION = "com.overlaycontrol.automata.PICK_COLOR_WITH_PROJECTION"
        const val ACTION_CAPTURE_TEACH_WITH_PROJECTION = "com.overlaycontrol.automata.CAPTURE_TEACH_WITH_PROJECTION"
        const val ACTION_PROJECTION_DENIED = "com.overlaycontrol.automata.PROJECTION_DENIED"
        const val ACTION_TOGGLE_START = "com.overlaycontrol.automata.TOGGLE_START"
        const val ACTION_SELECT_NODE = "com.overlaycontrol.automata.SELECT_NODE"
        const val ACTION_REFRESH = "com.overlaycontrol.automata.REFRESH"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_NODE_ID = "node_id"
        const val EXTRA_RULE_ID = "rule_id"
        const val EXTRA_TEACH_MODE = "teach_mode"

        @Volatile
        var instance: OverlayControllerService? = null
            private set
    }
}
