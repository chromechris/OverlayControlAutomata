package com.overlaycontrol.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.overlaycontrol.app.service.OverlayControllerService

/**
 * Transparent helper Activity used to request Android's mandatory MediaProjection consent dialog
 * cleanly for either:
 *  - Starting automation (`ACTION_START_WITH_PROJECTION`)
 *  - One-shot foreground Shape Detection / Color Picking (`ACTION_DETECT_SHAPE_WITH_PROJECTION`)
 */
class ProjectionPermissionActivity : AppCompatActivity() {

    private var mode: String = MODE_START
    private var targetNodeId: String? = null
    private var targetRuleId: String? = null
    private var teachMode: String? = null

    private val requestProjection =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                val action = when (mode) {
                    MODE_DETECT_SHAPE -> OverlayControllerService.ACTION_DETECT_SHAPE_WITH_PROJECTION
                    MODE_PICK_COLOR -> OverlayControllerService.ACTION_PICK_COLOR_WITH_PROJECTION
                    MODE_CAPTURE_TEACH -> OverlayControllerService.ACTION_CAPTURE_TEACH_WITH_PROJECTION
                    else -> OverlayControllerService.ACTION_START_WITH_PROJECTION
                }
                val intent = Intent(this, OverlayControllerService::class.java).apply {
                    this.action = action
                    putExtra(OverlayControllerService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(OverlayControllerService.EXTRA_RESULT_DATA, data)
                    putExtra(OverlayControllerService.EXTRA_NODE_ID, targetNodeId)
                    putExtra(OverlayControllerService.EXTRA_RULE_ID, targetRuleId)
                    putExtra(OverlayControllerService.EXTRA_TEACH_MODE, teachMode)
                }
                startForegroundService(intent)
            } else {
                val intent = Intent(this, OverlayControllerService::class.java).apply {
                    action = OverlayControllerService.ACTION_PROJECTION_DENIED
                }
                startService(intent)
            }
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_START
        targetNodeId = intent.getStringExtra(EXTRA_NODE_ID)
        targetRuleId = intent.getStringExtra(EXTRA_RULE_ID)
        teachMode = intent.getStringExtra(EXTRA_TEACH_MODE)
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        requestProjection.launch(manager.createScreenCaptureIntent())
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_NODE_ID = "node_id"
        const val EXTRA_RULE_ID = "rule_id"
        const val EXTRA_TEACH_MODE = "teach_mode"
        const val MODE_START = "start"
        const val MODE_DETECT_SHAPE = "detect_shape"
        const val MODE_PICK_COLOR = "pick_color"
        const val MODE_CAPTURE_TEACH = "capture_teach"
    }
}
