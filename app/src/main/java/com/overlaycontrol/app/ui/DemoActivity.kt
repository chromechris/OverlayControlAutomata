package com.overlaycontrol.app.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.overlaycontrol.app.data.ProfileStore
import com.overlaycontrol.app.engine.ScreenUtils
import com.overlaycontrol.app.model.AppProfile
import com.overlaycontrol.app.model.LinkedClicker
import com.overlaycontrol.app.model.NodeKind
import com.overlaycontrol.app.model.OverlayNode
import com.overlaycontrol.app.service.OverlayControllerService

/**
 * Interactive built-in sandbox screen so users can visually see & test:
 *  - A Watch Target Box that switches graphics (READY ↔ WAITING)
 *  - Two numbered Clicker Target Buttons that flash & count real hits
 *  - One-tap "Place Demo Overlay (W1 → C1 → C2)" button
 */
class DemoActivity : AppCompatActivity() {

    private lateinit var watchBox: LinearLayout
    private lateinit var watchBoxTitle: TextView
    private lateinit var watchBoxSub: TextView

    private var watchActive = false
    private val hitCounts = IntArray(3)
    private val hitViews = arrayOfNulls<TextView>(3)
    private val targetBoxes = arrayOfNulls<LinearLayout>(3)

    private fun dp(v: Float) = ScreenUtils.dpToPx(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(buildUi())
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            setPadding(dp(18f), dp(18f), dp(18f), dp(18f))
            gravity = Gravity.CENTER_HORIZONTAL
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left + dp(18f), bars.top + dp(12f), bars.right + dp(18f), bars.bottom + dp(16f))
            insets
        }

        // Top Bar
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10f) }
        }
        topRow.addView(makeBtn("← Back", "#212834", "#2D3643") { finish() })
        topRow.addView(TextView(this).apply {
            text = "  Interactive Demo Arena"
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 18f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(makeBtn("Reset Hits", "#212834", "#2D3643") {
            hitCounts.fill(0)
            refreshHitCounters()
        })
        root.addView(topRow)

        root.addView(TextView(this).apply {
            text = "Place W1 over the WATCH BOX below. When it flips green, W1 triggers C1 then C2 automatically."
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(2f), 0, dp(14f))
        })

        // Watch Target Box
        watchBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20f), dp(28f), dp(20f), dp(28f))
            background = roundBg("#1C222B", "#475569", 18f)
            setOnClickListener { toggleWatchState() }
        }
        watchBoxTitle = TextView(this).apply {
            text = "WAITING..."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 24f
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
        }
        watchBoxSub = TextView(this).apply {
            text = "Tap this box (or press Flip Graphic) to change pixels"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
        }
        watchBox.addView(watchBoxTitle)
        watchBox.addView(watchBoxSub)
        root.addView(watchBox, LinearLayout.LayoutParams(
            dp(220f),
            dp(160f)
        ).apply { bottomMargin = dp(18f) })

        // Row of 3 target buttons for Clickers
        val targetsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(20f) }
        }
        for (i in 0..2) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(8f), dp(20f), dp(8f), dp(20f))
                background = roundBg("#161B22", "#2D3643", 14f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(5f); marginEnd = dp(5f)
                }
                setOnClickListener { registerTargetHit(i) }
            }
            box.addView(TextView(this).apply {
                text = "Target ${i + 1}"
                setTextColor(Color.parseColor("#E6EDF3"))
                textSize = 14f
                paint.isFakeBoldText = true
            })
            val hitTv = TextView(this).apply {
                text = "Hits: 0"
                setTextColor(Color.parseColor("#22D3EE"))
                textSize = 13f
                setPadding(0, dp(4f), 0, 0)
            }
            box.addView(hitTv)
            hitViews[i] = hitTv
            targetBoxes[i] = box
            targetsRow.addView(box)
        }
        root.addView(targetsRow)

        // Control Buttons
        val flipBtn = makeBtn("⚡ Flip Graphic Inside Watch Box", "#155E75", "#22D3EE") {
            toggleWatchState()
        }
        flipBtn.textSize = 14f
        flipBtn.setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
        root.addView(flipBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10f) })

        val autoSetupBtn = makeBtn("Place Demo Overlay (W1 → C1 + C2)", "#166534", "#22C55E") {
            placeDemoOverlay()
        }
        autoSetupBtn.textSize = 14f
        autoSetupBtn.setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
        root.addView(autoSetupBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        return root
    }

    private fun toggleWatchState() {
        watchActive = !watchActive
        if (watchActive) {
            watchBox.background = roundBg("#166534", "#22C55E", 18f)
            watchBoxTitle.text = "READY! GO!"
            watchBoxTitle.setTextColor(Color.parseColor("#F0FDF4"))
            watchBoxSub.text = "Graphic changed (~90% of circle)"
            watchBoxSub.setTextColor(Color.parseColor("#BBF7D0"))
        } else {
            watchBox.background = roundBg("#1C222B", "#475569", 18f)
            watchBoxTitle.text = "WAITING..."
            watchBoxTitle.setTextColor(Color.parseColor("#94A3B8"))
            watchBoxSub.text = "Tap this box (or press Flip Graphic) to change pixels"
            watchBoxSub.setTextColor(Color.parseColor("#64748B"))
        }
    }

    private fun registerTargetHit(index: Int) {
        hitCounts[index]++
        hitViews[index]?.text = "Hits: ${hitCounts[index]}"
        val box = targetBoxes[index] ?: return
        box.background = roundBg("#14532D", "#4ADE80", 14f)
        box.postDelayed({
            box.background = roundBg("#161B22", "#2D3643", 14f)
        }, 280L)
    }

    private fun refreshHitCounters() {
        for (i in 0..2) {
            hitViews[i]?.text = "Hits: ${hitCounts[i]}"
        }
    }

    private fun placeDemoOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant 'Draw Over Other Apps' first.", Toast.LENGTH_SHORT).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }

        // Measure exact on-screen positions of the Watch Box and Targets 1 & 2!
        val wLoc = IntArray(2)
        watchBox.getLocationOnScreen(wLoc)
        val wx = wLoc[0] + watchBox.width / 2
        val wy = wLoc[1] + watchBox.height / 2

        val t1Loc = IntArray(2)
        targetBoxes[0]!!.getLocationOnScreen(t1Loc)
        val t1x = t1Loc[0] + targetBoxes[0]!!.width / 2
        val t1y = t1Loc[1] + targetBoxes[0]!!.height / 2

        val t2Loc = IntArray(2)
        targetBoxes[1]!!.getLocationOnScreen(t2Loc)
        val t2x = t2Loc[0] + targetBoxes[1]!!.width / 2
        val t2y = t2Loc[1] + targetBoxes[1]!!.height / 2

        val click1 = OverlayNode(
            name = "Click 1",
            kind = NodeKind.AUTO_CLICK,
            colorHex = "#22D3EE",
            x = t1x,
            y = t1y,
            autoRepeatOnTimer = false
        )
        val click2 = OverlayNode(
            name = "Click 2",
            kind = NodeKind.AUTO_CLICK,
            colorHex = "#22D3EE",
            x = t2x,
            y = t2y,
            autoRepeatOnTimer = false
        )
        val watch1 = OverlayNode(
            name = "Watch 1",
            kind = NodeKind.WATCH_ZONE,
            colorHex = "#22D3EE",
            x = wx,
            y = wy,
            radiusPx = 105,
            changeThresholdPercent = 10.0,
            pixelTolerance = 25,
            cooldownMs = 700,
            linkedClickers = mutableListOf(
                LinkedClicker(click1.id, delayBeforeMs = 0),
                LinkedClicker(click2.id, delayBeforeMs = 300)
            )
        )

        val demoProfile = AppProfile(
            overlayOpacity = 0.94f,
            showLabels = true,
            showConnectors = true,
            hapticOnTrigger = true,
            nodes = mutableListOf(watch1, click1, click2)
        )
        ProfileStore.replaceProfile(this, demoProfile)

        val svcIntent = Intent(this, OverlayControllerService::class.java).apply {
            action = OverlayControllerService.ACTION_REFRESH
        }
        ContextCompat.startForegroundService(this, svcIntent)
        Toast.makeText(this, "Demo placed! Tap W1 to inspect links, or ▶ Start to run.", Toast.LENGTH_LONG).show()
    }

    private fun makeBtn(label: String, bgHex: String, borderHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 12f
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(11f), dp(6f), dp(11f), dp(6f))
            background = roundBg(bgHex, borderHex, 9f)
            setOnClickListener { onClick() }
        }

    private fun roundBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1.2f), Color.parseColor(strokeHex))
        }
}
