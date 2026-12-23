package com.example.processor

import android.graphics.Bitmap
import android.util.Log
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.camera.Esp32CameraClient
import com.example.camera.FrameQualitySelector
import com.example.model.AskState
import com.example.model.FrameScoreResult
import com.example.offline.OfflineModelStore
import com.example.offline.OfflineVqaEngine
import com.example.network.SeeAssistBackendClient

/**
 * Result data holder for a processed SeeAssist question.
 */
data class ProcessedQuestionResult(
    val question: String,
    val answer: String,
    val selectedAi: String,
    val bestBitmap: Bitmap,
    val allScores: List<FrameScoreResult>,
    val selectedIndex: Int,
    val performanceDetails: String = ""
)

/**
 * Shared question processing pipeline used by both:
 * A) The normal "Ask SeeAssist" UI button
 * B) Continuous Hands-Free voice question execution
 *
 * Ensures identical:
 * - 2 stale-frame discards
 * - 5 fresh-frame captures
 * - Laplacian blur + contrast quality scoring
 * - Gradio / AI backend request handling
 */
class SeeAssistQuestionProcessor(
    private val esp32CameraClient: Esp32CameraClient = Esp32CameraClient(),
    private val frameQualitySelector: FrameQualitySelector = FrameQualitySelector(),
    private val backendClient: SeeAssistBackendClient = SeeAssistBackendClient(),
    private val offlineModelStore: OfflineModelStore? = null,
    private val offlineVqaEngine: OfflineVqaEngine? = null
) {
    companion object {
        private const val TAG = "SeeAssistProcessor"
    }

    /**
     * Experimental fast-vision input: only the SELECTED image sent to LFM is
     * downscaled, never the ESP32 capture or the user-visible preview.
     *
     * LFM2.5-VL uses a native-resolution vision encoder. Limiting the longest
     * side to 512 pixels can avoid additional high-resolution tiles. It can
     * reduce fine-detail/OCR accuracy, so validate against the old build.
     */
    private suspend fun prepareFastVisionJpeg(
        bitmap: Bitmap,
        originalBytes: ByteArray
    ): Pair<ByteArray, String> = withContext(Dispatchers.Default) {
        val originalWidth = bitmap.width
        val originalHeight = bitmap.height
        val biggestSide = max(originalWidth, originalHeight)
        if (biggestSide <= 512) {
            return@withContext originalBytes to "${originalWidth}×${originalHeight} (original)"
        }
        val ratio = 512f / biggestSide
        val newWidth = max(1, (originalWidth * ratio).roundToInt())
        val newHeight = max(1, (originalHeight * ratio).roundToInt())
        val scaled = Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
        try {
            val bytes = ByteArrayOutputStream().use { output ->
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
                    error("Fast vision JPEG conversion failed")
                }
                output.toByteArray()
            }
            Log.i(TAG, "Fast vision input: ${originalWidth}x${originalHeight} -> ${newWidth}x${newHeight}")
            bytes to "${newWidth}×${newHeight} (resized from ${originalWidth}×${originalHeight})"
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    suspend fun executePipeline(
        question: String,
        esp32Ip: String,
        backendUrl: String,
        useOfflineModel: Boolean = false,
        onProgress: (AskState) -> Unit = {}
    ): Result<ProcessedQuestionResult> {
        Log.i(TAG, "Starting SeeAssist Ask pipeline for question: \"$question\"")
        onProgress(AskState.QuestionRecognized(question))

        // 1. ESP32 Buffer Flushing (2 discarded frames to clear hardware cache)
        onProgress(AskState.FlushingCamera(question))
        val flushResult = esp32CameraClient.flushStaleFrames(esp32Ip)
        if (flushResult.isFailure) {
            val err = "Camera is not connected."
            Log.e(TAG, "ESP32 flush failed: ${flushResult.exceptionOrNull()?.message}")
            onProgress(AskState.Error(message = err, stage = "ESP32 Camera"))
            return Result.failure(Exception(err, flushResult.exceptionOrNull()))
        }

        // 2. Five-Frame Capture
        onProgress(AskState.CapturingFrames(question, 1, 5))
        val captureResult = esp32CameraClient.captureFiveFrames(esp32Ip) { current, total ->
            onProgress(AskState.CapturingFrames(question, current, total))
        }

        if (captureResult.isFailure) {
            val err = "Camera capture failed."
            Log.e(TAG, "Capture failed: ${captureResult.exceptionOrNull()?.message}")
            onProgress(AskState.Error(message = err, stage = "Camera Capture"))
            return Result.failure(Exception(err, captureResult.exceptionOrNull()))
        }

        val frames = captureResult.getOrThrow()

        // 3. Best-Frame Quality Scoring
        onProgress(AskState.SelectingBestFrame(question))
        val selectionResult = frameQualitySelector.selectBestFrame(frames)
        if (selectionResult.isFailure) {
            val err = "Failed to evaluate camera frame."
            Log.e(TAG, "Frame selection failed: ${selectionResult.exceptionOrNull()?.message}")
            onProgress(AskState.Error(message = err, stage = "Frame Selection"))
            return Result.failure(Exception(err, selectionResult.exceptionOrNull()))
        }

        val bestSelection = selectionResult.getOrThrow()

        // Prepare the inference-only copy without touching the selected frame
        // shown to the user. Non-offline backend uses the original image.
        val preparationStarted = SystemClock.elapsedRealtime()
        val prepared = if (useOfflineModel) {
            prepareFastVisionJpeg(bestSelection.frame.bitmap, bestSelection.frame.jpegBytes)
        } else {
            bestSelection.frame.jpegBytes to ""
        }
        val preparationMs = SystemClock.elapsedRealtime() - preparationStarted

        // 4. One camera pipeline, two explicitly selected AI inference routes.
        // Offline mode never contacts Gradio or another backend.
        onProgress(AskState.SendingToAI(question, bestSelection.frame.bitmap))
        onProgress(AskState.Analyzing(question, bestSelection.frame.bitmap))

        val aiResult: Result<Pair<String, String>> = if (useOfflineModel) {
            val store = offlineModelStore
            val engine = offlineVqaEngine
            when {
                store == null || engine == null ->
                    Result.failure(IllegalStateException("Offline AI runtime is not initialized."))
                !store.isInstalled(OfflineModelStore.Component.LANGUAGE) ||
                    !store.isInstalled(OfflineModelStore.Component.VISION) ->
                    Result.failure(IllegalStateException("Import both GGUF model files in Settings first."))
                else -> engine.answer(
                    store.installedFile(OfflineModelStore.Component.LANGUAGE).absolutePath,
                    store.installedFile(OfflineModelStore.Component.VISION).absolutePath,
                    prepared.first,
                    question
                ).map { it to "LFM2.5-VL-3B (On-device)" }
            }
        } else {
            backendClient.querySeeAssist(
                baseUrl = backendUrl,
                imageBytes = bestSelection.frame.jpegBytes,
                question = question
            ).map { it.answer to it.selectedAi }
        }

        if (aiResult.isFailure) {
            val reason = aiResult.exceptionOrNull()?.localizedMessage ?: "Unknown model error"
            val err = if (useOfflineModel)
                "Offline AI failed: $reason"
            else
                "AI backend is not available: $reason"
            Log.e(TAG, "Inference error: $reason")
            onProgress(AskState.Error(message = err, stage = if (useOfflineModel) "Offline LFM2.5" else "AI Backend"))
            return Result.failure(Exception(err, aiResult.exceptionOrNull()))
        }

        val (answer, aiName) = aiResult.getOrThrow()
        Log.i(TAG, "SeeAssist AI response received (engine: $aiName)")

        val result = ProcessedQuestionResult(
            question = question,
            answer = answer,
            selectedAi = aiName,
            bestBitmap = bestSelection.frame.bitmap,
            allScores = bestSelection.allScores,
            selectedIndex = bestSelection.score.frameIndex,
            performanceDetails = if (useOfflineModel) {
                "${offlineVqaEngine?.latestTimings().orEmpty()} | input ${prepared.second} | resize ${preparationMs}ms"
            } else ""
        )

        return Result.success(result)
    }
}
