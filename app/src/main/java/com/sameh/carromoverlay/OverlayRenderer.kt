package com.sameh.carromoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

class OverlayRenderer(context: Context) : View(context) {

    var boardRect = RectF(0.005f, 0.298f, 0.995f, 0.755f)
    var strikerPos = Vec2(0.5f, 0.82f)
    var hasStriker: Boolean = false
    var detectedPieces: List<Piece> = emptyList()
    var shots: List<ShotPath> = emptyList()
    var showGuides: Boolean = true
    var strongAim: Boolean = false
    var hideExpectedPath: Boolean = false
    var myPieceColor: Int = -1
    var playerPosition: Int = -1

    // ===== عدّاد القطع =====
    var blackCount: Int = 0
    var whiteCount: Int = 0
    var currentTurn: String = "في انتظار التعرف..."
    var detectorStatus: String = "AI: WAIT"

    // ---- إطار الرقعة ----
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 0, 229, 255); style = Paint.Style.STROKE; strokeWidth = 4f
    }
    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 148, 163, 184); style = Paint.Style.STROKE; strokeWidth = 2.5f
    }

    // ---- الجيوب (4 فقط في الأركان) ----
    private val pocketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val cornerPockets = listOf(
        Vec2(0.055f, 0.055f), Vec2(0.945f, 0.055f),
        Vec2(0.055f, 0.945f), Vec2(0.945f, 0.945f)
    )

    // ---- ألوان القطع والمضرب ----
    private val blackPiecePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 168, 85, 247); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val whitePiecePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val redPiecePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 250, 80, 80); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val strikerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 0, 255, 120); style = Paint.Style.STROKE; strokeWidth = 5f
    }

    // ---- خطوط المسار ----
    private val strikerShotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 255, 60, 120); style = Paint.Style.STROKE; strokeWidth = 6f
    }
    private val ballPathPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 0, 255, 128); style = Paint.Style.STROKE; strokeWidth = 5f
        pathEffect = DashPathEffect(floatArrayOf(24f, 16f), 0f)
    }
    private val targetRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 255, 215, 0); style = Paint.Style.STROKE; strokeWidth = 4f
    }
    private val pocketRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 0, 255, 128); style = Paint.Style.STROKE; strokeWidth = 4f
    }

    // ---- الـ HUD ----
    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 8, 12, 20); style = Paint.Style.FILL
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 32f; typeface = Typeface.DEFAULT_BOLD
    }
    private val hudTextPaint2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 120, 255, 160); textSize = 28f; typeface = Typeface.DEFAULT_BOLD
    }
    private val hudTextPaint3 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 255, 215, 64); textSize = 26f; typeface = Typeface.DEFAULT_BOLD
    }
    private val hudStatusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 56, 189, 248); textSize = 24f; typeface = Typeface.DEFAULT_BOLD
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!showGuides) return

        val left = width * boardRect.left
        val top = height * boardRect.top
        val right = width * boardRect.right
        val bottom = height * boardRect.bottom
        val bw = right - left
        val bh = bottom - top

        canvas.drawRect(left, top, right, bottom, borderPaint)
        val baseY = top + strikerPos.y * bh
        canvas.drawLine(left + bw * 0.16f, baseY, right - bw * 0.16f, baseY, baselinePaint)

        // 4 جيوب فقط
        for (p in cornerPockets) {
            canvas.drawCircle(left + p.x * bw, top + p.y * bh, minOf(bw, bh) * 0.035f, pocketPaint)
        }

        for (piece in detectedPieces) {
            val px = left + piece.pos.x * bw
            val py = top + piece.pos.y * bh
            val paint = when (piece.color) {
                PieceColor.BLACK -> blackPiecePaint
                PieceColor.WHITE -> whitePiecePaint
                PieceColor.RED -> redPiecePaint
            }
            canvas.drawCircle(px, py, minOf(bw, bh) * 0.025f, paint)
        }

        if (hasStriker) canvas.drawCircle(left + strikerPos.x * bw, top + strikerPos.y * bh, minOf(bw, bh) * 0.030f, strikerPaint)

        // ---- رسم المسار الهندسي: المضرب إلى نقطة التماس، ثم القطعة إلى الجيب ----
        val best = shots.firstOrNull()
        if (best != null && !hideExpectedPath) {
            val sx = left + best.start.x * bw
            val sy = top + best.start.y * bh
            val gx = left + best.ghost.x * bw
            val gy = top + best.ghost.y * bh
            val tx = left + best.target.x * bw
            val ty = top + best.target.y * bh
            val px = left + best.pocket.x * bw
            val py = top + best.pocket.y * bh

            strikerShotPaint.strokeWidth = if (strongAim) 9f else 6f
            canvas.drawLine(sx, sy, gx, gy, strikerShotPaint)
            canvas.drawCircle(gx, gy, minOf(bw, bh) * 0.030f, targetRingPaint)

            best.targetBounce?.let { b ->
                val bx = left + b.x * bw
                val by = top + b.y * bh
                canvas.drawLine(tx, ty, bx, by, ballPathPaint)
                canvas.drawLine(bx, by, px, py, ballPathPaint)
                canvas.drawCircle(bx, by, minOf(bw, bh) * 0.022f, targetRingPaint)
            } ?: canvas.drawLine(tx, ty, px, py, ballPathPaint)

            canvas.drawCircle(px, py, minOf(bw, bh) * 0.035f, pocketRingPaint)
        }

        // ---- الـ HUD المحدث (مع عدّاد القطع والدور وحالة النموذج) ----
        val boxW = (width - 40f).coerceAtLeast(300f)
        val boxH = if (best != null) 240f else 180f
        canvas.drawRoundRect(20f, 20f, 20f + boxW, 20f + boxH, 18f, 18f, hudBgPaint)

        var yPos = 60f
        canvas.drawText("موقعك: ${if (playerPosition == 0) "بالأعلى" else if (playerPosition == 1) "بالأسفل" else "تلقائي"} | لونك: ${if (myPieceColor == 0) "أسود" else if (myPieceColor == 1) "أبيض" else "تلقائي"}", 40f, yPos, hudTextPaint)
        yPos += 40f
        canvas.drawText("دورك الآن — جاهز للتحليل", 40f, yPos, hudTextPaint2)
        yPos += 40f
        canvas.drawText("القطع المتبقية: أسود $blackCount • أبيض $whiteCount", 40f, yPos, hudTextPaint3)
        yPos += 36f
        canvas.drawText(detectorStatus, 40f, yPos, hudStatusPaint)

        if (best != null) {
            yPos += 42f
            val line1 = "التصويب القوي | الاتجاه: ${best.angleDeg.toInt()}°"
            val line2 = "(${best.typeLabel}): الجيب ${best.pocketName} (${best.confidencePct}%)"
            canvas.drawText(line1, 40f, yPos, hudTextPaint)
            yPos += 35f
            canvas.drawText(line2, 40f, yPos, hudTextPaint2)
        }
    }
}
