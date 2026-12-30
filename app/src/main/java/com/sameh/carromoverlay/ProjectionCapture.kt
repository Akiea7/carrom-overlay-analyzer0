
package com.sameh.carromoverlay

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface

class ProjectionCapture(
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val dpi: Int,
    private val onProjectionStopped: (() -> Unit)? = null,
    private val onStateChanged: ((String) -> Unit)? = null
) {

    companion object {
        private const val TAG = "CarromCapture"
    }

    private val reader = ImageReader.newInstance(
        width,
        height,
        PixelFormat.RGBA_8888,
        3
    )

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
            Log.e(TAG, "State callback failed", t)
        }
    }

    private val projectionCallback =
        object : MediaProjection.Callback() {

            override fun onStop() {
                setState("PROJ_STOPPED")

                try {
                    virtualDisplay?.release()
                } catch (t: Throwable) {
                    Log.e(TAG, "Display release failed", t)
                }

                virtualDisplay = null

                try {
                    onProjectionStopped?.invoke()
                } catch (t: Throwable) {
                    Log.e(TAG, "Stop callback failed", t)
                }
            }
        }

    fun start(onFrameReady: (ImageReader) -> Unit) {

        if (width <= 0 || height <= 0 || dpi <= 0) {
            setState("BAD_SIZE:${width}x$height/$dpi")
            return
        }

        try {
            if (captureThread == null) {
                captureThread =
                    HandlerThread("ProjectionCaptureThread").apply {
                        start()
                    }

                captureHandler =
                    Handler(captureThread!!.looper)
            }

            if (!callbackRegistered) {
                projection.registerCallback(
                    projectionCallback,
                    captureHandler
                )

                callbackRegistered = true
            }

            reader.setOnImageAvailableListener(
                { imageReader ->

                    frameCount++
                    setState("FRAME:$frameCount")

                    try {
                        onFrameReady(imageReader)
                    } catch (t: Throwable) {
                        setState(
                            "FRAME_ERR:${t.javaClass.simpleName}"
                        )

                        Log.e(TAG, "Frame callback failed", t)
                    }
                },
                captureHandler
            )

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
            Log.e(TAG, "Capture start failed", t)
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

            setState(
                if (virtualDisplay == null) {
                    "VD_NULL"
                } else {
                    "VD_RESET_OK"
                }
            )

        } catch (t: Throwable) {
            setState("VD_RESET_ERR:${t.javaClass.simpleName}")
            Log.e(TAG, "setSurface failed", t)
        }
    }

    fun stop() {

        try {
            virtualDisplay?.release()
        } catch (t: Throwable) {
            Log.e(TAG, "Display release failed", t)
        }

        virtualDisplay = null

        try {
            reader.setOnImageAvailableListener(null, null)
            reader.close()
        } catch (t: Throwable) {
            Log.e(TAG, "Reader close failed", t)
        }

        if (callbackRegistered) {
            try {
                projection.unregisterCallback(projectionCallback)
            } catch (t: Throwable) {
                Log.e(TAG, "Callback unregister failed", t)
            }

            callbackRegistered = false
        }

        try {
            captureThread?.quitSafely()
        } catch (t: Throwable) {
            Log.e(TAG, "Thread stop failed", t)
        }

        captureThread = null
        captureHandler = null

        try {
            projection.stop()
        } catch (t: Throwable) {
            Log.e(TAG, "Projection stop failed", t)
        }

        setState("STOPPED")
    }
}
