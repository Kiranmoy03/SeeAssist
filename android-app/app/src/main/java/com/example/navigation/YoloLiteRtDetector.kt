package com.example.navigation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * User-imported YOLO26n LiteRT model (Ultralytics 8.4.249).
 *
 * Verified input: float32 NCHW [1,3,320,320], RGB 0..1.
 * Verified output: float32 [1,84,2100], xywh + 80 class scores.
 * This model has NO embedded NMS. Coordinates are normalized 0..1.
 *
 * Instances must be created, run and closed on ONE background thread.
 * Experimental object observations only; no distance or route safety.
 */
class YoloLiteRtDetector(modelFile: File) : AutoCloseable {
    companion object {
        private const val SIZE = 320
        private const val ANCHORS = 2100
        private const val CHANNELS = 84
        private const val MIN_SCORE = 0.45f
        private val NAMES = arrayOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus",
            "train", "truck", "boat", "traffic light", "fire hydrant",
            "stop sign", "parking meter", "bench", "bird", "cat", "dog",
            "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe",
            "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
            "skis", "snowboard", "sports ball", "kite", "baseball bat",
            "baseball glove", "skateboard", "surfboard", "tennis racket",
            "bottle", "wine glass", "cup", "fork", "knife", "spoon",
            "bowl", "banana", "apple", "sandwich", "orange", "broccoli",
            "carrot", "hot dog", "pizza", "donut", "cake", "chair",
            "couch", "potted plant", "bed", "dining table", "toilet",
            "tv", "laptop", "mouse", "remote", "keyboard", "cell phone",
            "microwave", "oven", "toaster", "sink", "refrigerator",
            "book", "clock", "vase", "scissors", "teddy bear",
            "hair drier", "toothbrush"
        )
    }

    private val interpreter = Interpreter(modelFile, Interpreter.Options().apply {
        setNumThreads(4)
    })
    private val inputBuffer = ByteBuffer.allocateDirect(SIZE * SIZE * 3 * 4).order(ByteOrder.nativeOrder())
    private val outputBuffer = ByteBuffer.allocateDirect(CHANNELS * ANCHORS * 4).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(SIZE * SIZE)
    private val inputFloats = FloatArray(SIZE * SIZE * 3)

    init {
        check(interpreter.inputTensorCount == 1 && interpreter.outputTensorCount == 1) {
            "Expected one input and one output tensor"
        }
        check(interpreter.getInputTensor(0).shape().contentEquals(intArrayOf(1, 3, SIZE, SIZE))) {
            "Unexpected YOLO input tensor shape"
        }
        check(interpreter.getOutputTensor(0).shape().contentEquals(intArrayOf(1, CHANNELS, ANCHORS))) {
            "Unexpected YOLO output tensor shape"
        }
    }

    data class FrameResult(
        val preview: Bitmap,
        val detections: List<NavigationDetection>,
        val inferenceMillis: Long
    )

    private data class Candidate(
        val cls: Int, val score: Float,
        val x1: Float, val y1: Float, val x2: Float, val y2: Float
    )

    fun detect(jpeg: ByteArray): FrameResult {
        val original = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: error("ESP32 returned an invalid JPEG")
        val width = original.width
        val height = original.height
        val scale = min(SIZE.toFloat() / width, SIZE.toFloat() / height)
        val scaledWidth = width * scale
        val scaledHeight = height * scale
        val offsetX = (SIZE - scaledWidth) / 2f
        val offsetY = (SIZE - scaledHeight) / 2f

        val resized = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(resized)
            canvas.drawColor(Color.rgb(114, 114, 114))
            canvas.drawBitmap(
                original, null,
                RectF(offsetX, offsetY, offsetX + scaledWidth, offsetY + scaledHeight),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
            resized.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
            val planeSize = SIZE * SIZE
            for (index in pixels.indices) {
                val px = pixels[index]
                inputFloats[index] = Color.red(px) / 255f
                inputFloats[planeSize + index] = Color.green(px) / 255f
                inputFloats[2 * planeSize + index] = Color.blue(px) / 255f
            }
        } finally {
            resized.recycle()
        }

        val started = SystemClock.elapsedRealtime()
        inputBuffer.clear()
        inputBuffer.asFloatBuffer().put(inputFloats)
        inputBuffer.rewind()
        outputBuffer.clear()
        interpreter.run(inputBuffer, outputBuffer)
        outputBuffer.rewind()
        val predictions = FloatArray(CHANNELS * ANCHORS)
        outputBuffer.asFloatBuffer().get(predictions)
        val elapsed = SystemClock.elapsedRealtime() - started
        check(predictions.size == CHANNELS * ANCHORS) {
            "Unexpected YOLO output size: ${predictions.size}"
        }

        fun toNormalized(value: Float): Float =
            if (value > 1.25f) value / SIZE else value

        val candidates = ArrayList<Candidate>()
        for (i in 0 until ANCHORS) {
            var bestClass = -1
            var bestScore = MIN_SCORE
            for (cls in NAMES.indices) {
                val score = predictions[(4 + cls) * ANCHORS + i]
                if (score.isFinite() && score > bestScore) {
                    bestClass = cls
                    bestScore = score
                }
            }
            if (bestClass < 0) continue

            val cx = toNormalized(predictions[i])
            val cy = toNormalized(predictions[ANCHORS + i])
            val w = toNormalized(predictions[2 * ANCHORS + i])
            val h = toNormalized(predictions[3 * ANCHORS + i])
            if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite() ||
                w <= 0f || h <= 0f) continue

            val x1 = (((cx - w / 2f) * SIZE - offsetX) / scaledWidth).coerceIn(0f, 1f)
            val y1 = (((cy - h / 2f) * SIZE - offsetY) / scaledHeight).coerceIn(0f, 1f)
            val x2 = (((cx + w / 2f) * SIZE - offsetX) / scaledWidth).coerceIn(0f, 1f)
            val y2 = (((cy + h / 2f) * SIZE - offsetY) / scaledHeight).coerceIn(0f, 1f)
            if (x1 >= x2 || y1 >= y2) continue
            candidates.add(Candidate(bestClass, bestScore, x1, y1, x2, y2))
        }

        // Standard per-class NMS for raw 84 x 2100 predictions.
        val selected = ArrayList<Candidate>()
        for (candidate in candidates.sortedByDescending { it.score }) {
            if (selected.size >= 15) break
            if (selected.any { it.cls == candidate.cls && intersectionOverUnion(it, candidate) > 0.45f }) {
                continue
            }
            selected.add(candidate)
        }
        return FrameResult(
            preview = original,
            detections = selected.map {
                NavigationDetection(NAMES[it.cls], it.score, it.x1, it.x2)
            },
            inferenceMillis = elapsed
        )
    }

    private fun intersectionOverUnion(a: Candidate, b: Candidate): Float {
        val overlapWidth = max(0f, min(a.x2, b.x2) - max(a.x1, b.x1))
        val overlapHeight = max(0f, min(a.y2, b.y2) - max(a.y1, b.y1))
        val intersection = overlapWidth * overlapHeight
        val aArea = (a.x2 - a.x1) * (a.y2 - a.y1)
        val bArea = (b.x2 - b.x1) * (b.y2 - b.y1)
        return intersection / max(0.000001f, aArea + bArea - intersection)
    }

    override fun close() {
        interpreter.close()
    }
}
