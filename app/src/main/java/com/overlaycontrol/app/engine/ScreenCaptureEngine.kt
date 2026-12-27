package com.overlaycontrol.app.engine

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.nio.ByteBuffer

/**
 * Wraps Android MediaProjection + VirtualDisplay + ImageReader on a dedicated background thread.
 * Registers MediaProjection.Callback BEFORE createVirtualDisplay() as required on Android 14+.
 */
class ScreenCaptureEngine(
    private val context: Context,
    private val onFrame: (buffer: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int) -> Unit,
    private val onStopped: () -> Unit
) {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var lastFrameBytes: ByteArray? = null
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastRowStride = 0
    private var lastPixelStride = 0
    private val frameLock = Any()

    @Volatile
    var isActive: Boolean = false
        private set

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stop()
            onStopped()
        }
    }

    @SuppressLint("WrongConstant")
    fun start(resultCode: Int, data: Intent): Boolean {
        stop()

        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = runCatching { manager.getMediaProjection(resultCode, data) }.onFailure {
            Log.e(TAG, "getMediaProjection failed", it)
        }.getOrNull() ?: return false
        projection = mp

        val metrics = ScreenUtils.getRealScreenMetrics(context)
        Log.i(TAG, "Starting capture ${metrics.widthPx}x${metrics.heightPx} @ ${metrics.densityDpi}dpi")
        val t = HandlerThread("OverlayCaptureThread").apply { start() }
        val h = Handler(t.looper)
        thread = t
        handler = h

        // Android 14+ requirement: register callback before createVirtualDisplay
        mp.registerCallback(projectionCallback, h)

        val reader = ImageReader.newInstance(
            metrics.widthPx,
            metrics.heightPx,
            PixelFormat.RGBA_8888,
            2
        )
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            var image: Image? = null
            try {
                image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                val plane = image.planes[0]
                val buf = plane.buffer
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val w = image.width
                val hPx = image.height

                // Cache latest raw bytes for on-demand baseline Snapshot even if screen goes static
                synchronized(frameLock) {
                    val isFirst = lastFrameBytes == null
                    val required = buf.remaining()
                    val dest = if (lastFrameBytes?.size == required) lastFrameBytes!! else ByteArray(required)
                    buf.rewind()
                    buf.get(dest)
                    lastFrameBytes = dest
                    lastWidth = w
                    lastHeight = hPx
                    lastRowStride = rowStride
                    lastPixelStride = pixelStride
                    buf.rewind()
                    if (isFirst) {
                        Log.i(TAG, "First frame captured: ${w}x${hPx} rowStride=$rowStride pixelStride=$pixelStride bytes=$required")
                    }
                }

                onFrame(buf, w, hPx, rowStride, pixelStride)
            } catch (t: Throwable) {
                Log.w(TAG, "Frame capture error", t)
            } finally {
                image?.close()
            }
        }, h)

        virtualDisplay = mp.createVirtualDisplay(
            "OverlayControlCapture",
            metrics.widthPx,
            metrics.heightPx,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            h
        )

        isActive = true
        return true
    }

    /**
     * Reads the most recently captured frame (safe even when the screen is completely static).
     */
    fun withLatestFrame(block: (buffer: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int) -> Unit): Boolean {
        synchronized(frameLock) {
            val bytes = lastFrameBytes ?: return false
            val buf = ByteBuffer.wrap(bytes)
            block(buf, lastWidth, lastHeight, lastRowStride, lastPixelStride)
            return true
        }
    }

    /**
     * Converts the latest cached RGBA_8888 frame into an ARGB_8888 Bitmap (handling row padding safely).
     */
    fun copyLatestFrameToBitmap(): Bitmap? {
        val bytes: ByteArray
        val w: Int
        val h: Int
        val rowStride: Int
        val pixelStride: Int
        synchronized(frameLock) {
            bytes = lastFrameBytes?.clone() ?: return null
            w = lastWidth
            h = lastHeight
            rowStride = lastRowStride
            pixelStride = lastPixelStride
        }
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        var out = 0
        for (y in 0 until h) {
            val rowBase = y * rowStride
            for (x in 0 until w) {
                val idx = rowBase + x * pixelStride
                if (idx + 3 < bytes.size) {
                    val r = bytes[idx].toInt() and 0xFF
                    val g = bytes[idx + 1].toInt() and 0xFF
                    val b = bytes[idx + 2].toInt() and 0xFF
                    pixels[out++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                } else {
                    pixels[out++] = 0xFF000000.toInt()
                }
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Copies a cropped screen rectangle from a frame buffer into an ARGB_8888 Bitmap.
     */
    fun cropFromFrame(
        buffer: ByteBuffer,
        frameWidth: Int,
        frameHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        rectX: Int,
        rectY: Int,
        rectW: Int,
        rectH: Int
    ): Bitmap? {
        val x0 = rectX.coerceIn(0, frameWidth - 1)
        val y0 = rectY.coerceIn(0, frameHeight - 1)
        val cw = rectW.coerceAtLeast(1).coerceAtMost(frameWidth - x0)
        val ch = rectH.coerceAtLeast(1).coerceAtMost(frameHeight - y0)
        if (cw <= 0 || ch <= 0) return null
        val pixels = IntArray(cw * ch)
        val limit = buffer.limit()
        var out = 0
        for (y in 0 until ch) {
            val rowBase = (y0 + y) * rowStride
            for (x in 0 until cw) {
                val idx = rowBase + (x0 + x) * pixelStride
                if (idx + 2 < limit) {
                    val r = buffer.get(idx).toInt() and 0xFF
                    val g = buffer.get(idx + 1).toInt() and 0xFF
                    val b = buffer.get(idx + 2).toInt() and 0xFF
                    pixels[out++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                } else {
                    pixels[out++] = 0xFF000000.toInt()
                }
            }
        }
        return Bitmap.createBitmap(pixels, cw, ch, Bitmap.Config.ARGB_8888)
    }

    fun stop() {
        isActive = false
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null

        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null

        try {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        } catch (_: Throwable) {}
        projection = null

        try { thread?.quitSafely() } catch (_: Throwable) {}
        thread = null
        handler = null

        synchronized(frameLock) {
            lastFrameBytes = null
        }
    }

    companion object {
        private const val TAG = "OverlayControl"
    }
}
