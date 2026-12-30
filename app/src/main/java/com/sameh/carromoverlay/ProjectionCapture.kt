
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
    private val onProjectionStopped: (() -> Unit)? = null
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

    private fun updateState(state: String) {
        lastState = state
        Log.d(TAG, state)
    }

    private val projectionCallback =
        object : MediaProjection.Callback() {

            override fun onStop() {
                updateState("PROJ_STOPPED")

                try {
                    virtualDisplay?.release()
                } catch (e: Exception) {
                    Log.e(TAG, "VirtualDisplay release failed", e)
                }

                virtualDisplay = null

                try {
                    onProjectionStopped?.invoke()
                } catch (e: Exception) {
                    Log.e(TAG, "Projection stop callback failed", e)
                }
            }
        }

    fun start(onFrameReady: (ImageReader) -> Unit) {

        if (width <= 0 || height <= 0 || dpi <= 0) {
            updateState("BAD_SIZE")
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
                    updateState("FRAME:$frameCount")

                    try {
                        onFrameReady(imageReader)
                    } catch (e: Exception) {
                        updateState(
                            "FRAME_ERR:${e.javaClass.simpleName}"
                        )
                        Log.e(TAG, "Frame processing failed", e)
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
                updateState("VD_NULL")
            } else {
                updateState("VD_OK:${width}x${height}")
            }

        } catch (e: Exception) {
            updateState("START_ERR:${e.javaClass.simpleName}")
            Log.e(TAG, "Capture start failed", e)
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

            updateState(
                if (virtualDisplay == null) {
                    "VD_NULL"
                } else {
                    "VD_RESET_OK"
                }
            )

        } catch (e: Exception) {
            updateState("SURFACE_ERR:${e.javaClass.simpleName}")
            Log.e(TAG, "setSurface failed", e)
        }
    }

    fun stop() {

        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Display release failed", e)
        }

        virtualDisplay = null

        try {
            reader.setOnImageAvailableListener(null, null)
            reader.close()
        } catch (e: Exception) {
            Log.e(TAG, "Reader close failed", e)
        }

        if (callbackRegistered) {
            try {
                projection.unregisterCallback(projectionCallback)
            } catch (e: Exception) {
                Log.e(TAG, "Callback unregister failed", e)
            }

            callbackRegistered = false
        }

        try {
            captureThread?.quitSafely()
        } catch (e: Exception) {
            Log.e(TAG, "Thread stop failed", e)
        }

        captureThread = null
        captureHandler = null

        try {
            projection.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Projection stop failed", e)
        }

        updateState("STOPPED")
    }
}
