package com.sameh.carromoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class PieceColor { BLACK, WHITE, RED }

data class Piece(val pos: Vec2, val color: PieceColor)

data class DetectedBoard(
    val striker: Vec2?,
    val pieces: List<Piece>,
    val boardRect: RectF
) {
    val piecePoints: List<Vec2> get() = pieces.map { it.pos }
}

private data class BoxCand(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val score: Float,
    val clsId: Int
)

object BoardDetector {

    private const val MODEL_ASSET = "best.tflite"
    private const val NUM_CLASSES = 4
    private const val CONF_THR = 0.35f
    private const val IOU_THR = 0.62f

    @Volatile
    var lastStatus: String = "INIT"

    @Volatile
    private var interpreter: Interpreter? = null
    private var modelLoadFailed = false

    private val strikerLower = Scalar(35.0, 80.0, 80.0)
    private val strikerUpper = Scalar(85.0, 255.0, 255.0)
    private val blackLower = Scalar(0.0, 0.0, 0.0)
    private val blackUpper = Scalar(180.0, 90.0, 70.0)
    private val whiteLower = Scalar(0.0, 0.0, 210.0)
    private val whiteUpper = Scalar(180.0, 40.0, 255.0)

    fun detect(frame: Bitmap, fallbackBoardRect: RectF, appContext: Context? = null): DetectedBoard? {
        // Yalla Ludo uses a square board placed in the middle of the portrait screen.
        // The renderer supplies the calibrated normalized board rectangle. Do not
        // redetect the tan playing surface every frame: that crops off the corner
        // pockets and changes the coordinate system while pieces are being tracked.
        val boardRect = RectF(
            fallbackBoardRect.left.coerceIn(0f, 0.95f),
            fallbackBoardRect.top.coerceIn(0f, 0.95f),
            fallbackBoardRect.right.coerceIn(0.05f, 1f),
            fallbackBoardRect.bottom.coerceIn(0.05f, 1f)
        )
        if (boardRect.width() < 0.2f || boardRect.height() < 0.2f) {
            lastStatus = "BOARD_RECT_INVALID"
            return null
        }
        val left = (frame.width * boardRect.left).toInt().coerceIn(0, frame.width - 1)
        val top = (frame.height * boardRect.top).toInt().coerceIn(0, frame.height - 1)
        val right = (frame.width * boardRect.right).toInt().coerceIn(left + 1, frame.width)
        val bottom = (frame.height * boardRect.bottom).toInt().coerceIn(top + 1, frame.height)
        if (right - left < 40 || bottom - top < 40) {
            lastStatus = "ROI_SMALL"
            return null
        }

        val roiBitmap = Bitmap.createBitmap(frame, left, top, right - left, bottom - top)
        val tfliteResult = if (appContext != null) {
            try {
                detectWithTflite(roiBitmap, appContext, boardRect)
            } catch (t: Throwable) {
                lastStatus = "TFLITE_ERR:${t.javaClass.simpleName}"
                null
            }
        } else {
            lastStatus = "NO_CTX"
            null
        }
        val cvResult = try {
            // The green striker in Yalla Ludo can be missed by the trained detector.
            // Run the colour fallback as a striker supplement, not as a replacement
            // for the model's piece classifications.
            detectWithOpenCv(roiBitmap, boardRect)
        } catch (t: Throwable) {
            lastStatus = "CV_ERR:${t.javaClass.simpleName}"
            null
        } finally {
            if (roiBitmap != frame && !roiBitmap.isRecycled) roiBitmap.recycle()
        }

        if (tfliteResult != null) {
            val striker = tfliteResult.striker ?: cvResult?.striker
            val pieces = tfliteResult.pieces
            lastStatus = "TFLITE:${pieces.size}" + if (striker != null && tfliteResult.striker == null) "+CV_STRIKER" else ""
            return DetectedBoard(striker, pieces, RectF(boardRect))
        }

        return cvResult
    }

    private fun detectBoardRect(frame: Bitmap): RectF? {
        val src = Mat()
        val hsv = Mat()
        val mask = Mat()
        val hierarchy = Mat()
        val contours = mutableListOf<MatOfPoint>()
        try {
            Utils.bitmapToMat(frame, src)
            Imgproc.cvtColor(src, hsv, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(hsv, hsv, Imgproc.COLOR_RGB2HSV)
            // Carrom Pool wood playing surface: warm tan/brown hue.
            Core.inRange(hsv, Scalar(5.0, 25.0, 80.0), Scalar(28.0, 255.0, 255.0), mask)
            val k = max(9, frame.width / 45)
            val oddK = if (k % 2 == 0) k + 1 else k
            val kernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_RECT, Size(oddK.toDouble(), oddK.toDouble())
            )
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kernel)
            kernel.release()
            Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val minArea = frame.width.toDouble() * frame.height.toDouble() * 0.12
            val candidates = contours.mapNotNull { c ->
                val area = Imgproc.contourArea(c)
                if (area < minArea) return@mapNotNull null
                val r = Imgproc.boundingRect(c)
                val aspect = r.width.toFloat() / r.height.toFloat().coerceAtLeast(1f)
                if (aspect !in 0.72f..1.28f) return@mapNotNull null
                r to area
            }.sortedByDescending { it.second }
            val rect = candidates.firstOrNull()?.first ?: return null

            // A small safety inset removes the decorative outside rail while retaining
            // the playing field and pocket centres. Board crop remains square.
            val padX = (rect.width * 0.003f).toInt()
            val padY = (rect.height * 0.003f).toInt()
            val l = (rect.x + padX).coerceAtLeast(0)
            val t = (rect.y + padY).coerceAtLeast(0)
            val r = (rect.x + rect.width - padX).coerceAtMost(frame.width)
            val b = (rect.y + rect.height - padY).coerceAtMost(frame.height)
            if (r - l < 100 || b - t < 100) return null
            return RectF(
                l.toFloat() / frame.width, t.toFloat() / frame.height,
                r.toFloat() / frame.width, b.toFloat() / frame.height
            )
        } catch (_: Throwable) {
            return null
        } finally {
            contours.forEach { it.release() }
            src.release(); hsv.release(); mask.release(); hierarchy.release()
        }
    }

    private fun getInterpreter(context: Context): Interpreter? {
        if (modelLoadFailed) return null
        interpreter?.let { return it }
        synchronized(this) {
            interpreter?.let { return it }
            return try {
                val mapped = loadAssetModel(context, MODEL_ASSET)
                val opts = Interpreter.Options().apply { numThreads = 4 }
                Interpreter(mapped, opts).also {
                    interpreter = it
                    lastStatus = "TFLITE_READY"
                }
            } catch (_: Throwable) {
                modelLoadFailed = true
                lastStatus = "NO_ASSET"
                null
            }
        }
    }

    private fun loadAssetModel(context: Context, assetName: String): MappedByteBuffer {
        val afd = context.assets.openFd(assetName)
        FileInputStream(afd.fileDescriptor).use { fis ->
            val channel = fis.channel
            return channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
        }
    }

    private fun detectWithTflite(roi: Bitmap, context: Context, boardRect: RectF): DetectedBoard? {
        val interp = getInterpreter(context) ?: return null
        val inputTensor = interp.getInputTensor(0)
        val inputShape = inputTensor.shape()
        if (inputTensor.dataType().toString() != "FLOAT32") {
            lastStatus = "INPUT_DTYPE:${inputTensor.dataType()}"
            return null
        }
        if (inputShape.size != 4 || inputShape[0] != 1 || inputShape[3] != 3) {
            lastStatus = "INPUT_SHAPE_ERR"
            return null
        }
        val inputH = inputShape[1]
        val inputW = inputShape[2]
        val scaled = Bitmap.createScaledBitmap(roi, inputW, inputH, true)
        val inputBuf = bitmapToInputBuffer(scaled)
        if (scaled != roi) scaled.recycle()

        val outputTensor = interp.getOutputTensor(0)
        val outShape = outputTensor.shape()
        if (outputTensor.dataType().toString() != "FLOAT32") {
            lastStatus = "OUTPUT_DTYPE:${outputTensor.dataType()}"
            return null
        }
        if (outShape.size != 3 || outShape[0] != 1) {
            lastStatus = "SHAPE_ERR:${outShape.contentToString()}"
            return null
        }
        val dim1 = outShape[1]
        val dim2 = outShape[2]
        val channelFirst = dim1 == (4 + NUM_CLASSES) && dim2 > dim1
        val channelLast = dim2 == (4 + NUM_CLASSES) && dim1 > dim2
        if (!channelFirst && !channelLast) {
            lastStatus = "LAYOUT_ERR:${outShape.contentToString()}"
            return null
        }
        val output = Array(1) { Array(dim1) { FloatArray(dim2) } }
        interp.run(inputBuf, output)

        val candidates = mutableListOf<BoxCand>()
        val numBoxes = if (channelFirst) dim2 else dim1

        for (i in 0 until numBoxes) {
            val cx: Float
            val cy: Float
            val wBox: Float
            val hBox: Float
            val clsScores = FloatArray(NUM_CLASSES)

            if (channelFirst) {
                cx = output[0][0][i]
                cy = output[0][1][i]
                wBox = output[0][2][i]
                hBox = output[0][3][i]
                for (c in 0 until NUM_CLASSES) clsScores[c] = output[0][4 + c][i]
            } else {
                cx = output[0][i][0]
                cy = output[0][i][1]
                wBox = output[0][i][2]
                hBox = output[0][i][3]
                for (c in 0 until NUM_CLASSES) clsScores[c] = output[0][i][4 + c]
            }

            var bestCls = 0
            var bestScore = clsScores[0]
            for (c in 1 until NUM_CLASSES) {
                if (clsScores[c] > bestScore) {
                    bestScore = clsScores[c]
                    bestCls = c
                }
            }
            if (bestScore < CONF_THR) continue

            val pixelCoords = cx > 2f || cy > 2f || wBox > 2f || hBox > 2f
            val scaleX = if (pixelCoords) inputW.toFloat() else 1f
            val scaleY = if (pixelCoords) inputH.toFloat() else 1f
            val ncx = cx / scaleX
            val ncy = cy / scaleY
            val nw = wBox / scaleX
            val nh = hBox / scaleY

            candidates.add(
                BoxCand(
                    x1 = (ncx - nw / 2f).coerceIn(0f, 1f),
                    y1 = (ncy - nh / 2f).coerceIn(0f, 1f),
                    x2 = (ncx + nw / 2f).coerceIn(0f, 1f),
                    y2 = (ncy + nh / 2f).coerceIn(0f, 1f),
                    score = bestScore,
                    clsId = bestCls
                )
            )
        }

        val kept = nms(candidates, IOU_THR)
        lastStatus = "TFLITE:${kept.size}"
        if (kept.isEmpty()) return null

        val bestStriker = kept.filter { it.clsId == 2 }.maxByOrNull { it.score }
        val strikerPos = bestStriker?.let {
            Vec2((it.x1 + it.x2) * 0.5f, (it.y1 + it.y2) * 0.5f)
        }
        val pieces = mutableListOf<Piece>()

        for (b in kept) {
            val pt = Vec2((b.x1 + b.x2) * 0.5f, (b.y1 + b.y2) * 0.5f)
            when (b.clsId) {
                0 -> pieces += Piece(pt, PieceColor.BLACK)
                1 -> pieces += Piece(pt, PieceColor.RED)
                2 -> Unit
                3 -> pieces += Piece(pt, PieceColor.WHITE)
            }
        }

        val filtered = if (strikerPos != null) {
            pieces.filter { hypot(it.pos.x - strikerPos.x, it.pos.y - strikerPos.y) > 0.025f }
        } else pieces
        if (filtered.isEmpty() && strikerPos == null) return null
        return DetectedBoard(striker = strikerPos, pieces = filtered.take(19), boardRect = RectF(boardRect))
    }

    private fun bitmapToInputBuffer(bitmap: Bitmap): ByteBuffer {
        val inputW = bitmap.width
        val inputH = bitmap.height
        val buf = ByteBuffer.allocateDirect(1 * inputW * inputH * 3 * 4)
        buf.order(ByteOrder.nativeOrder())
        val pixels = IntArray(inputW * inputH)
        bitmap.getPixels(pixels, 0, inputW, 0, 0, inputW, inputH)
        for (px in pixels) {
            buf.putFloat(((px shr 16) and 0xFF) / 255f)
            buf.putFloat(((px shr 8) and 0xFF) / 255f)
            buf.putFloat((px and 0xFF) / 255f)
        }
        buf.rewind()
        return buf
    }

    private fun nms(boxes: List<BoxCand>, iouThr: Float): List<BoxCand> {
        val sorted = boxes.sortedByDescending { it.score }
        val selected = mutableListOf<BoxCand>()
        for (cand in sorted) {
            var overlap = false
            for (chosen in selected) {
                if (cand.clsId == chosen.clsId && iou(cand, chosen) > iouThr) {
                    overlap = true
                    break
                }
            }
            if (!overlap) selected += cand
        }
        return selected
    }

    private fun iou(a: BoxCand, b: BoxCand): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
        if (inter <= 0f) return 0f
        val areaA = max(0f, a.x2 - a.x1) * max(0f, a.y2 - a.y1)
        val areaB = max(0f, b.x2 - b.x1) * max(0f, b.y2 - b.y1)
        return inter / (areaA + areaB - inter + 1e-6f)
    }

    private fun detectWithOpenCv(roi: Bitmap, boardRect: RectF): DetectedBoard? {
        val w = roi.width.toFloat()
        val h = roi.height.toFloat()
        val src = Mat()
        Utils.bitmapToMat(roi, src)
        Imgproc.cvtColor(src, src, Imgproc.COLOR_RGBA2RGB)

        val hsv = Mat()
        Imgproc.cvtColor(src, hsv, Imgproc.COLOR_RGB2HSV)
        Imgproc.GaussianBlur(hsv, hsv, Size(5.0, 5.0), 0.0)
        src.release()

        val mStriker = Mat(); val mBlack = Mat(); val mWhite = Mat()
        Core.inRange(hsv, strikerLower, strikerUpper, mStriker)
        Core.inRange(hsv, blackLower, blackUpper, mBlack)
        Core.inRange(hsv, whiteLower, whiteUpper, mWhite)

        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0))
        for (m in listOf(mStriker, mBlack, mWhite)) {
            Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, kernel)
            Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, kernel)
        }
        kernel.release()

        val strikerPts = findCenters(mStriker, 250.0, 4000.0, 0.40)
        val blackPts = findCenters(mBlack, 180.0, 3000.0, 0.40)
        val whitePts = findCenters(mWhite, 180.0, 3000.0, 0.40)
        // Red board markings resemble the queen; do not infer a queen from HSV blobs.
        // Queen classification is left to the trained detector until fixed markers are
        // explicitly masked by a calibrated board template.
        val redPts = emptyList<Point>()

        hsv.release()
        mStriker.release(); mBlack.release(); mWhite.release()

        val striker = strikerPts
            .map { Vec2((it.x / w).toFloat(), (it.y / h).toFloat()) }
            .minByOrNull { minOf(kotlin.math.abs(it.y - 0.18f), kotlin.math.abs(it.y - 0.82f)) }

        val pieces = mutableListOf<Piece>()
        pieces += blackPts.map { Piece(Vec2((it.x / w).toFloat(), (it.y / h).toFloat()), PieceColor.BLACK) }
        pieces += whitePts.map { Piece(Vec2((it.x / w).toFloat(), (it.y / h).toFloat()), PieceColor.WHITE) }
        pieces += redPts.map  { Piece(Vec2((it.x / w).toFloat(), (it.y / h).toFloat()), PieceColor.RED) }

        val finalPieces = if (striker != null) {
            pieces.filter { hypot(it.pos.x - striker.x, it.pos.y - striker.y) > 0.025f }
        } else pieces

        lastStatus = "CV:${finalPieces.size}"
        if (finalPieces.isEmpty() && striker == null) return null
        return DetectedBoard(striker = striker, pieces = finalPieces.take(19), boardRect = RectF(boardRect))
    }

    private fun findCenters(mask: Mat, minArea: Double, maxArea: Double, minCirc: Double): List<Point> {
        val contours = mutableListOf<MatOfPoint>()
        val hierarchy = Mat()
        val out = mutableListOf<Point>()
        try {
            Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            for (contour in contours) {
                val area = Imgproc.contourArea(contour)
                if (area < minArea || area > maxArea) continue

                val contour2f = MatOfPoint2f(*contour.toArray())
                try {
                    val perimeter = Imgproc.arcLength(contour2f, true)
                    if (perimeter < 1e-3) continue
                    val circularity = 4.0 * PI * area / (perimeter * perimeter)
                    if (circularity < minCirc) continue

                    val moments = Imgproc.moments(contour2f)
                    if (moments.m00 < 1e-3) continue
                    out.add(Point(moments.m10 / moments.m00, moments.m01 / moments.m00))
                } finally {
                    contour2f.release()
                }
            }
        } finally {
            hierarchy.release()
            contours.forEach { it.release() }
        }
        return out
    }
}
