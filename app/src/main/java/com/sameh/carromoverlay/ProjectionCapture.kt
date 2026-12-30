package com.sameh.carromoverlay
package com.sameh.carromoverlay

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.util.Log

class ProjectionCapture(
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val dpi: Int,
    private val onProjectionStopped: (() -> Unit)? = null,
    private val onStateChanged: ((String) -> Unit)? = null
) {
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    private var virtualDisplay: VirtualDisplay? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var callbackRegistered = false

    @Volatile
    var lastState: String = "IDLE"
        private set

    @Volatile
    var frameCount: Long = 0L
        private set

    private fun setState(value: String) {
        lastState = value
        try {
            onStateChanged?.invoke(value)
        } catch (t: Throwable) {
            Log.e("CarromCapture", "State callback failed", t)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            setState("PROJ_STOPPED")
            try { virtualDisplay?.release() } catch (_: Throwable) {}
            virtualDisplay = null
            try { onProjectionStopped?.invoke() } catch (t: Throwable) {
                Log.e("CarromCapture", "Projection stop callback failed", t)
            }
        }
    }

    fun start(onFrameReady: (ImageReader) -> Unit) {
        if (width <= 0 || height <= 0 || dpi <= 0) {
            setState("BAD_SIZE:${width}x${height}/$dpi")
            return
        }

        if (captureThread == null) {
            captureThread = HandlerThread("ProjectionCaptureThread").apply { start() }
            captureHandler = Handler(captureThread!!.looper)
        }

        if (!callbackRegistered) {
            try {
                projection.registerCallback(projectionCallback, captureHandler)
                callbackRegistered = true
            } catch (t: Throwable) {
                setState("CALLBACK_ERR:${t.javaClass.simpleName}")
                Log.e("CarromCapture", "registerCallback failed", t)
                return
            }
        }

        reader.setOnImageAvailableListener({ ir ->
            frameCount++
            setState("FRAME:$frameCount")
            try {
                onFrameReady(ir)
            } catch (t: Throwable) {
                setState("FRAME_ERR:${t.javaClass.simpleName}")
                Log.e("CarromCapture", "Frame callback failed", t)
            }
        }, captureHandler)

        try {
            virtualDisplay?.release()
            virtualDisplay = projection.createVirtualDisplay(
                "CarromCapture",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                captureHandler
            )
            if (virtualDisplay == null) {
                setState("VD_NULL")
            } else {
                setState("VD_OK:${width}x$height")
            }
        } catch (t: Throwable) {
            setState("VD_ERR:${t.javaClass.simpleName}")
            Log.e("CarromCapture", "createVirtualDisplay failed", t)
        }
    }

    fun setSurface(surface: Surface?) {
        try {
            virtualDisplay?.release()
            virtualDisplay = projection.createVirtualDisplay(
                "CarromCapture",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface ?: reader.surface,
                null,
                captureHandler
            )
            setState(if (virtualDisplay == null) "VD_NULL" else "VD_RESET_OK")
        } catch (t: Throwable) {
            setState("VD_RESET_ERR:${t.javaClass.simpleName}")
            Log.e("CarromCapture", "setSurface failed", t)
        }
    }

    fun stop() {
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { reader.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { reader.close() } catch (_: Throwable) {}
        if (callbackRegistered) {
            try { projection.unregisterCallback(projectionCallback) } catch (_: Throwable) {}
            callbackRegistered = false
        }
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        try { projection.stop() } catch (_: Throwable) {}
        setState("STOPPED")
    }
}
