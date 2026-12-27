package com.overlaycontrol.app.engine

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager

data class ScreenMetrics(val widthPx: Int, val heightPx: Int, val densityDpi: Int)

object ScreenUtils {
    fun getRealScreenMetrics(context: Context): ScreenMetrics {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            val dpi = context.resources.displayMetrics.densityDpi
            ScreenMetrics(bounds.width(), bounds.height(), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            ScreenMetrics(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    fun dpToPx(context: Context, dp: Float): Int =
        (dp * context.resources.displayMetrics.density + 0.5f).toInt()
}
