package com.example.navigation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

/**
 * Users import their exported 320x320 YOLO26n model once.
 * It is kept in private app storage and isn't uploaded or deleted by app updates.
 */
class NavigationModelStore(private val context: Context) {
    val modelFile: File
        get() = File(File(context.filesDir, "navigation_models"), "yolo26n.tflite")

    fun isInstalled(): Boolean {
        val f = modelFile
        if (!f.isFile || f.length() < 1_000_000 || f.length() > 50_000_000) return false
        return try {
            FileInputStream(f).use { stream ->
                val header = ByteArray(8)
                stream.read(header) == 8 &&
                    header.copyOfRange(4, 8).contentEquals("TFL3".toByteArray())
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun importModel(uri: Uri) = withContext(Dispatchers.IO) {
        val fileName = context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: ""
        require(fileName.equals("yolo26n.tflite", true)) {
            "Select the exported yolo26n.tflite file."
        }
        val dst = modelFile
        dst.parentFile?.mkdirs()
        val temp = File(dst.parentFile, "yolo26n.tflite.part")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                temp.outputStream().buffered().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var copied = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        copied += n
                        require(copied <= 50_000_000L) { "Model file too large." }
                        output.write(buffer, 0, n)
                    }
                }
            } ?: error("Could not open model file")
            check(temp.length() >= 1_000_000L) { "Model file is incomplete" }
            val header = ByteArray(8)
            FileInputStream(temp).use { check(it.read(header) == 8) }
            check(header.copyOfRange(4, 8).contentEquals("TFL3".toByteArray())) {
                "Selected file is not a TFLite model"
            }
            if (dst.exists()) check(dst.delete()) { "Could not replace old model" }
            check(temp.renameTo(dst)) { "Cannot finish model import" }
        } finally {
            temp.delete()
        }
    }
}
