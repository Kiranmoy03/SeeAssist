package com.example.offline

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Installs locally selected GGUF model files into app-private storage.
 * This class only imports files; it does not run the model.
 */
class OfflineModelStore(private val context: Context) {
    enum class Component(
        val fileName: String,
        val expectedName: String,
        val minimumBytes: Long
    ) {
        LANGUAGE(
            "SeeAssist-LFM25-Q4_K_M.gguf",
            "SeeAssist-LFM25-Q4_K_M",
            1_000_000_000L
        ),
        VISION(
            "SeeAssist-mmproj-F16.gguf",
            "SeeAssist-mmproj-F16",
            400_000_000L
        )
    }

    private val directory: File
        get() = File(context.filesDir, "seeassist_models")

    fun installedFile(component: Component): File =
        File(directory, component.fileName)

    fun isInstalled(component: Component): Boolean {
        val file = installedFile(component)
        return file.isFile && file.length() >= component.minimumBytes && hasGgufHeader(file)
    }

    /**
     * Reads directly from Android's system document picker in bounded chunks.
     * Never loads large model weights into JVM memory.
     *
     * The onProgress callback runs on the caller's Main dispatcher.
     */
    suspend fun install(
        component: Component,
        uri: Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long?) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var displayName: String? = null
        var expectedSize: Long? = null
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        .takeIf { it >= 0 }?.let { index ->
                            displayName = cursor.getString(index)
                        }
                    cursor.getColumnIndex(OpenableColumns.SIZE)
                        .takeIf { it >= 0 }?.let { index ->
                            if (!cursor.isNull(index)) {
                                expectedSize = cursor.getLong(index).takeIf { it > 0L }
                            }
                        }
                }
            }

        val actualName = displayName ?: ""
        if (!actualName.contains(component.expectedName, ignoreCase = true) ||
            !actualName.endsWith(".gguf", ignoreCase = true)
        ) {
            throw IOException("Choose the correct SeeAssist ${component.fileName} file.")
        }

        val inputSize = expectedSize
        if (inputSize != null && inputSize < component.minimumBytes) {
            throw IOException("Selected model file is unexpectedly small.")
        }

        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Unable to create the app model directory.")
        }

        val freeBytes = StatFs(directory.absolutePath).availableBytes
        val safetyBuffer = 256L * 1024 * 1024
        if (inputSize != null && freeBytes < inputSize + safetyBuffer) {
            throw IOException("Not enough phone storage to import this model.")
        }

        val temp = File(directory, "${component.fileName}.part")
        try {
            val source = resolver.openInputStream(uri)
                ?: throw IOException("The selected model could not be opened.")
            var copied = 0L
            var nextUpdate = 0L
            source.use { input ->
                temp.outputStream().buffered().use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val bytes = input.read(buffer)
                        if (bytes < 0) break
                        if (bytes == 0) continue
                        output.write(buffer, 0, bytes)
                        copied += bytes
                        if (copied >= nextUpdate) {
                            withContext(Dispatchers.Main) {
                                onProgress(copied, inputSize)
                            }
                            nextUpdate = copied + 16L * 1024 * 1024
                        }
                    }
                }
            }
            if (copied < component.minimumBytes || !hasGgufHeader(temp)) {
                throw IOException("Model file is incomplete or does not have a GGUF header.")
            }
            if (inputSize != null && copied != inputSize) {
                throw IOException("Incomplete copy: model size did not match the source.")
            }
            val destination = installedFile(component)
            // Never delete the last working copy until the replacement is complete.
            // Rename .part to final filename only after full verification.
            if (destination.exists() && !destination.delete()) {
                throw IOException("Unable to replace the existing installed model.")
            }
            if (!temp.renameTo(destination)) {
                throw IOException("Unable to finish model import.")
            }
            withContext(Dispatchers.Main) { onProgress(copied, inputSize) }
            destination
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun hasGgufHeader(file: File): Boolean = try {
        FileInputStream(file).use { stream ->
            val header = ByteArray(4)
            stream.read(header) == 4 &&
                header.contentEquals(byteArrayOf(0x47, 0x47, 0x55, 0x46))
        }
    } catch (_: Exception) {
        false
    }
}
