package com.sameh.carromoverlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.media.Image
import android.media.MediaRecorder
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class OverlayService : Service() {

    companion object {
        private const val PREFS_NAME = "mustafiz_prefs"
        private const val KEY_PASSWORD = "app_password"
        private const val KEY_GAME_ID = "game_id"
        private const val DEFAULT_PASSWORD = "1234"
        private const val DEFAULT_GAME_ID = "54574145998"
    }

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerThread = HandlerThread("OverlayDetectorThread").apply { start() }
    private val workerHandler = Handler(workerThread.looper)

    private var bubbleView: View? = null
    private var panelView: View? = null
    private var renderer: OverlayRenderer? = null
    private var capture: ProjectionCapture? = null

    private var lastDetectMs = 0L
    @Volatile private var isDetecting = false
    @Volatile private var analysisRunning = true

    private var mediaRecorder: MediaRecorder? = null
    private var isRecording = false
    private var recordingStartTime: Long = 0

    override fun onCreate() {
        super.onCreate()
        try {
    val loaded = org.opencv.android.OpenCVLoader.initDebug()

    android.util.Log.e(
        "OpenCV",
        if (loaded) "OPENCV_NATIVE_OK" else "OPENCV_NATIVE_FAILED"
    )

    renderer?.detectorStatus =
        if (loaded) "AI: OPENCV_NATIVE_OK"
        else "AI: OPENCV_NATIVE_FAILED"

} catch (t: Throwable) {
    android.util.Log.e("OpenCV", "Native loading failed", t)
}
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForeground(101, buildNotification())
        addOverlayCanvas()
        addFloatingBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }
        if (code == Activity.RESULT_OK && data != null && capture == null) {
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mgr.getMediaProjection(code, data)
            val realMetrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            val realDisplay = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay
            realDisplay.getRealMetrics(realMetrics)
            capture = ProjectionCapture(
                projection = projection,
                width = realMetrics.widthPixels,
                height = realMetrics.heightPixels,
                dpi = realMetrics.densityDpi,
                onProjectionStopped = {
                    mainHandler.post {
                        renderer?.detectorStatus = "AI: PROJ_STOPPED"
                        renderer?.invalidate()
                    }
                },
                onStateChanged = { state ->
                    mainHandler.post {
                        // Keep capture diagnostics visible instead of leaving the initial WAIT label.
                        if (state.startsWith("VD_") || state.startsWith("BAD_") ||
                            state.startsWith("CALLBACK_") || state.startsWith("FRAME_ERR") ||
                            state == "PROJ_STOPPED" || state == "STOPPED") {
                            renderer?.detectorStatus = "AI: $state"
                            renderer?.invalidate()
                        }
                    }
                }
            ).also { cap ->
                cap.start { reader ->
                    val now = SystemClock.elapsedRealtime()
                    if (!analysisRunning || isDetecting || now - lastDetectMs < 350L) {
                        reader.acquireLatestImage()?.close()
                        return@start
                    }
                    val image = reader.acquireLatestImage()
                    if (image == null) {
                        mainHandler.post {
                            renderer?.detectorStatus = "AI: FRAME_EMPTY"
                            renderer?.invalidate()
                        }
                        return@start
                    }
                    lastDetectMs = now
                    isDetecting = true
                    mainHandler.post {
                        // This proves that MediaProjection is delivering frames.
                        if (renderer?.detectorStatus == "AI: WAIT" || renderer?.detectorStatus?.startsWith("AI: VD_") == true) {
                            renderer?.detectorStatus = "AI: FRAME_RECEIVED"
                            renderer?.invalidate()
                        }
                    }
                    workerHandler.post {
                        try {
                            processFrame(image)
                        } catch (t: Throwable) {
                            android.util.Log.e("CarromOverlay", "processFrame failed", t)

                            val details = generateSequence(t) { it.cause }
                                .take(4)
                                .joinToString(" <- ") {
                                    "${it.javaClass.simpleName}: ${it.message ?: "No message"}"
                                }

                            mainHandler.post {
                                renderer?.detectorStatus = "AI: ${details.take(180)}"
                                renderer?.invalidate()
                            }
                        } finally {
                            try {
                                image.close()
                            } catch (_: Throwable) {
                            }
                            isDetecting = false
                        }
                    }
                }
                mainHandler.post {
                    renderer?.detectorStatus = "AI: ${cap.lastState}"
                    renderer?.invalidate()
                }
            }
        }
        return START_STICKY
    }

    private fun processFrame(image: Image) {
        val currentRenderer = renderer ?: return
        val rect = RectF(currentRenderer.boardRect)
        val bitmap = imageToBitmap(image) ?: return
        try {
            val detected = BoardDetector.detect(bitmap, rect, applicationContext)
            if (detected == null) {
                mainHandler.post {
                    currentRenderer.detectorStatus = "AI: NO_DETECTION (${BoardDetector.lastStatus})"
                    currentRenderer.hasStriker = false
                    currentRenderer.detectedPieces = emptyList()
                    currentRenderer.shots = emptyList()
                    currentRenderer.invalidate()
                }
                return
            }
            // Keep every detected piece as an obstacle. Only the selected colour is
            // eligible as a target; opponent coins must remain in collision checks.
            val targetColors = when (currentRenderer.myPieceColor) {
                0 -> setOf(PieceColor.BLACK)
                1 -> setOf(PieceColor.WHITE)
                else -> setOf(PieceColor.BLACK, PieceColor.WHITE)
            }
            val blackCount = detected.pieces.count { it.color == PieceColor.BLACK }
            val whiteCount = detected.pieces.count { it.color == PieceColor.WHITE }
            val shots = detected.striker?.let {
                BoardGeometry.computeShots(
                    striker = it,
                    pieces = detected.pieces,
                    maxResults = 4,
                    targetColors = targetColors
                )
            } ?: emptyList()
            mainHandler.post {
                currentRenderer.detectorStatus = "AI: ${BoardDetector.lastStatus}"
                currentRenderer.boardRect = RectF(detected.boardRect)
                detected.striker?.let { currentRenderer.strikerPos = it }
                currentRenderer.hasStriker = detected.striker != null
                currentRenderer.detectedPieces = detected.pieces
                currentRenderer.shots = shots
                currentRenderer.blackCount = blackCount
                currentRenderer.whiteCount = whiteCount
                currentRenderer.invalidate()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val buffer = plane.buffer
        buffer.rewind()
        val raw = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buffer)
        return if (rowPadding == 0) raw else {
            val cropped = Bitmap.createBitmap(raw, 0, 0, width, height)
            raw.recycle()
            cropped
        }
    }

    private fun addOverlayCanvas() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        renderer = OverlayRenderer(this).apply {
            // Never display invented target positions before a real detection exists.
            shots = emptyList()
            hasStriker = false
        }
        windowManager.addView(renderer, params)
    }

    private fun addFloatingBubble() {
        val params = WindowManager.LayoutParams(
            dp(56f), dp(56f),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12f); y = dp(120f)
        }
        val bubble = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_compass)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF1A0A2E.toInt())
                setStroke(dp(2f), 0xFFA855F7.toInt())
            }
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            setColorFilter(0xFFD8B4FE.toInt())
        }
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        var longPressTriggered = false
        val longPressRunnable = Runnable { longPressTriggered = true; toggleCalibrationPanel() }
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    longPressTriggered = false
                    startX = params.x; startY = params.y
                    touchX = event.rawX; touchY = event.rawY
                    mainHandler.postDelayed(longPressRunnable, longPressTimeout)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX; val dy = event.rawY - touchY
                    if (kotlin.math.hypot(dx, dy) > 15f) mainHandler.removeCallbacks(longPressRunnable)
                    params.x = startX + dx.toInt(); params.y = startY + dy.toInt()
                    windowManager.updateViewLayout(bubble, params)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!longPressTriggered && event.action == MotionEvent.ACTION_UP) {
                        val moved = kotlin.math.hypot(event.rawX - touchX, event.rawY - touchY)
                        if (moved < 15f) toggleCalibrationPanel()
                    }
                    true
                }
                else -> false
            }
        }
        bubbleView = bubble
        windowManager.addView(bubble, params)
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    private fun neonBg(active: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(14f).toFloat()
        setColor(if (active) 0xFF3B1A6E.toInt() else 0xFF160A2B.toInt())
        setStroke(dp(2f), if (active) 0xFF22C55E.toInt() else 0xFFA855F7.toInt())
    }

    private fun makeNeonButton(label: String, active: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label; textSize = 13f; setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD; isAllCaps = false
            background = neonBg(active)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, dp(5f), 0, dp(5f)); layoutParams = lp
            setOnClickListener { onClick() }
        }

    private fun toggleCalibrationPanel() {
        if (panelView != null) { removePanel(); return }
        buildPanel()
    }
    private fun removePanel() { panelView?.let { windowManager.removeView(it) }; panelView = null }
    private fun rebuildPanel() { removePanel(); buildPanel() }

    private fun buildPanel() {
        val r = renderer ?: return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
        }
        column.addView(TextView(this).apply {
            text = "👑 المستفز"; textSize = 22f; setTextColor(0xFFD8B4FE.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        })
        column.addView(TextView(this).apply {
            text = "ID: ${prefs.getString(KEY_GAME_ID, DEFAULT_GAME_ID)}"
            textSize = 12f; setTextColor(0xFF9CA3AF.toInt()); gravity = Gravity.CENTER
        })
        column.addView(makeNeonButton(if (analysisRunning) "⏸ إيقاف التحليل" else "▶ تشغيل التحليل", analysisRunning) {
            analysisRunning = !analysisRunning; rebuildPanel()
        })
        column.addView(makeNeonButton(if (r.strongAim) "⚡ التصويب القوي: مفعل" else "⚡ التصويب القوي: متوقف", r.strongAim) {
            r.strongAim = !r.strongAim; r.invalidate(); rebuildPanel()
        })
        column.addView(makeNeonButton(if (r.hideExpectedPath) "👁 إظهار المسار" else "👁 إخفاء المسار", r.hideExpectedPath) {
            r.hideExpectedPath = !r.hideExpectedPath; r.invalidate(); rebuildPanel()
        })
        column.addView(makeNeonButton(if (isRecording) "⏹ إيقاف التسجيل" else "🔴 تسجيل الشاشة", isRecording) {
            if (isRecording) stopRecording() else startRecording(); rebuildPanel()
        })
        column.addView(makeNeonButton("⬆ موقع اللاعب: بالأعلى", r.playerPosition == 0) {
            r.playerPosition = 0; r.strikerPos = Vec2(r.strikerPos.x, 0.82f); r.invalidate(); rebuildPanel()
        })
        column.addView(makeNeonButton("⬇ موقع اللاعب: بالأسفل", r.playerPosition == 1) {
            r.playerPosition = 1; r.strikerPos = Vec2(r.strikerPos.x, 0.18f); r.invalidate(); rebuildPanel()
        })
        column.addView(makeNeonButton("⚫ قطعك: أسود", r.myPieceColor == 0) {
            r.myPieceColor = 0; rebuildPanel()
        })
        column.addView(makeNeonButton("⚪ قطعك: أبيض", r.myPieceColor == 1) {
            r.myPieceColor = 1; rebuildPanel()
        })
        column.addView(makeNeonButton("🎨 تلقائي", r.myPieceColor == -1) {
            r.myPieceColor = -1; rebuildPanel()
        })
        column.addView(makeNeonButton("🔑 تغيير كلمة المرور") { showPasswordDialog() })
        column.addView(makeNeonButton("🆔 تغيير ID الحساب") { showGameIdDialog() })
        column.addView(makeNeonButton(if (bubbleView?.visibility == View.VISIBLE) "🙈 إخفاء الأيقونة" else "👁 إظهار الأيقونة") {
            bubbleView?.visibility = if (bubbleView?.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
            rebuildPanel()
        })
        column.addView(makeNeonButton("✕ إغلاق اللوحة") { removePanel() })
        val scroll = ScrollView(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = dp(20f).toFloat()
                setColor(0xF00A0614.toInt()); setStroke(dp(2f), 0xFFA855F7.toInt())
            }
            addView(column)
        }
        val params = WindowManager.LayoutParams(
            dp(300f), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(50f) }
        panelView = scroll
        windowManager.addView(scroll, params)
    }

    private fun startRecording() {
        try {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val file = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "carrom_$timestamp.mp4")
            mediaRecorder = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(file.absolutePath)
                setVideoEncodingBitRate(4000000)
                setVideoFrameRate(30)
                setVideoSize(540, 960)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                prepare()
            }
            capture?.setSurface(mediaRecorder?.surface)
            mediaRecorder?.start()
            isRecording = true
            recordingStartTime = System.currentTimeMillis()
            Toast.makeText(this, "🔴 بدأ التسجيل", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "❌ فشل: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRecording() {
        try {
            mediaRecorder?.stop(); mediaRecorder?.release(); mediaRecorder = null
            isRecording = false
            Toast.makeText(this, "✅ تم الحفظ", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "❌ خطأ", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showPasswordDialog() {
        val input = EditText(this).apply {
            hint = "كلمة المرور الجديدة"; setTextColor(Color.WHITE)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            background = GradientDrawable().apply {
                cornerRadius = dp(10f).toFloat(); setColor(0xFF160A2B.toInt()); setStroke(2, 0xFFA855F7.toInt())
            }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20f), dp(20f), dp(20f), dp(20f))
            addView(TextView(this@OverlayService).apply {
                text = "أدخل كلمة المرور الجديدة:"; setTextColor(Color.WHITE); textSize = 16f
            })
            addView(input)
        }
        android.app.AlertDialog.Builder(this).setTitle("تغيير كلمة المرور").setView(layout)
            .setPositiveButton("حفظ") { _, _ ->
                val newPwd = input.text.toString()
                if (newPwd.isNotEmpty()) {
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_PASSWORD, newPwd).apply()
                    Toast.makeText(this, "✅ تم", Toast.LENGTH_SHORT).show()
                }
            }.setNegativeButton("إلغاء", null).create().show()
    }

    private fun showGameIdDialog() {
        val input = EditText(this).apply {
            hint = "ID الحساب الجديد"; setTextColor(Color.WHITE)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            background = GradientDrawable().apply {
                cornerRadius = dp(10f).toFloat(); setColor(0xFF160A2B.toInt()); setStroke(2, 0xFFA855F7.toInt())
            }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20f), dp(20f), dp(20f), dp(20f))
            addView(TextView(this@OverlayService).apply {
                text = "أدخل ID الحساب:"; setTextColor(Color.WHITE); textSize = 16f
            })
            addView(input)
        }
        android.app.AlertDialog.Builder(this).setTitle("تغيير ID").setView(layout)
            .setPositiveButton("حفظ") { _, _ ->
                val newId = input.text.toString()
                if (newId.isNotEmpty()) {
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_GAME_ID, newId).apply()
                    Toast.makeText(this, "✅ تم", Toast.LENGTH_SHORT).show()
                    rebuildPanel()
                }
            }.setNegativeButton("إلغاء", null).create().show()
    }

    private fun buildNotification(): Notification {
        val channelId = "carrom_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Overlay Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        return Notification.Builder(this, channelId)
            .setContentTitle("المستفز — التراكب نشط")
            .setSmallIcon(android.R.drawable.ic_menu_view).build()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        workerThread.quitSafely()
        if (isRecording) stopRecording()
        capture?.stop()
        panelView?.let { windowManager.removeView(it) }
        bubbleView?.let { windowManager.removeView(it) }
        renderer?.let { windowManager.removeView(it) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
