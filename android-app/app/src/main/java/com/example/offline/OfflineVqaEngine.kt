package com.example.offline

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * CPU-only offline vision-language prototype. No network or Gradio dependency.
 *
 * Do not invoke this on the main thread. The first call loads both models and
 * can be expensive; this deliberately prioritizes correctness over speed.
 * Realme 12+ memory, heat and latency have NOT been validated yet.
 */
class OfflineVqaEngine {
    companion object {
        init { System.loadLibrary("seeassist-vqa") }
    }

    private external fun warmUpModelsNative(modelPath: String, visionPath: String)
    private external fun lastTimingsNative(): String

    suspend fun prewarm(languageModelPath: String, visionModelPath: String) =
        withContext(Dispatchers.Default) {
            runCatching {
                warmUpModelsNative(languageModelPath, visionModelPath)
            }.onFailure { Log.w("SeeAssistOfflineVQA", "Preload failed: ${it.message}") }
        }

    fun latestTimings(): String = lastTimingsNative()

    private external fun answerFromJpeg(
        modelPath: String,
        visionPath: String,
        jpeg: ByteArray,
        question: String
    ): String

    suspend fun answer(
        languageModelPath: String,
        visionModelPath: String,
        jpeg: ByteArray,
        question: String
    ): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            answerFromJpeg(languageModelPath, visionModelPath, jpeg, question)
                .trim()
                .ifEmpty { error("The offline model did not return an answer.") }
                .also { Log.i("SeeAssistOfflineVQA", latestTimings()) }
        }
    }
}
