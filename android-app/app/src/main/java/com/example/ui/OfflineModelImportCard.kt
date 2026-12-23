package com.example.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.offline.OfflineModelStore
import com.example.offline.OfflineVqaEngine
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Import the SeeAssist GGUF language model and vision projector after users
 * copy both downloaded files onto their phone. No cloud upload is involved.
 *
 * Only file import is currently implemented; inference will be wired separately.
 */
@Composable
fun OfflineModelImportCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { OfflineModelStore(context.applicationContext) }
    var languageInstalled by remember { mutableStateOf(store.isInstalled(OfflineModelStore.Component.LANGUAGE)) }
    var visionInstalled by remember { mutableStateOf(store.isInstalled(OfflineModelStore.Component.VISION)) }
    var importing by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var target by remember { mutableStateOf(OfflineModelStore.Component.LANGUAGE) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && !importing) {
            val selected = target
            importing = true
            message = ""
            scope.launch {
                try {
                    store.install(selected, uri) { copied, total ->
                        val mb = copied / 1_000_000L
                        progress = if (total != null && total > 0L) {
                            "${mb} MB / ${total / 1_000_000L} MB copied"
                        } else {
                            "${mb} MB copied"
                        }
                    }
                    languageInstalled = store.isInstalled(OfflineModelStore.Component.LANGUAGE)
                    visionInstalled = store.isInstalled(OfflineModelStore.Component.VISION)
                    message = "${selected.fileName} imported successfully."
                } catch (error: Exception) {
                    message = "Import failed: ${error.localizedMessage ?: "Unknown error"}"
                } finally {
                    importing = false
                    progress = ""
                }
            }
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "Offline SeeAssist Model Files",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                "Import the two GGUF files downloaded from Kaggle. " +
                    "They stay on this phone; nothing is uploaded to GitHub or a cloud server.",
                style = MaterialTheme.typography.bodySmall
            )

            Text(
                "Trained LFM2.5 Q4 model: " +
                    if (languageInstalled) "Imported" else "Not imported",
                style = MaterialTheme.typography.bodyMedium
            )
            Button(
                enabled = !importing,
                onClick = {
                    target = OfflineModelStore.Component.LANGUAGE
                    picker.launch(arrayOf("*/*"))
                }
            ) {
                Text("Import 1.67 GB language model")
            }

            Text(
                "Vision component: " +
                    if (visionInstalled) "Imported" else "Not imported",
                style = MaterialTheme.typography.bodyMedium
            )
            Button(
                enabled = !importing,
                onClick = {
                    target = OfflineModelStore.Component.VISION
                    picker.launch(arrayOf("*/*"))
                }
            ) {
                Text("Import 0.85 GB vision component")
            }

            if (languageInstalled && visionInstalled) {
                Button(
                    enabled = !importing && !testing,
                    onClick = {
                        testing = true
                        testResult = "Loading trained model and processing an offline test image..."
                        scope.launch {
                            try {
                                val jpeg = ByteArrayOutputStream().use { out ->
                                    val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
                                    try {
                                        bitmap.eraseColor(Color.WHITE)
                                        val canvas = android.graphics.Canvas(bitmap)
                                        val paint = android.graphics.Paint().apply {
                                            isAntiAlias = true
                                            color = Color.BLUE
                                        }
                                        canvas.drawCircle(105f, 105f, 64f, paint)
                                        paint.color = Color.RED
                                        canvas.drawRect(210f, 65f, 290f, 150f, paint)
                                        bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                                        out.toByteArray()
                                    } finally {
                                        bitmap.recycle()
                                    }
                                }
                                val result = OfflineVqaEngine().answer(
                                    store.installedFile(OfflineModelStore.Component.LANGUAGE).absolutePath,
                                    store.installedFile(OfflineModelStore.Component.VISION).absolutePath,
                                    jpeg,
                                    "What color is the circle? Answer in one word."
                                )
                                testResult = result.fold(
                                    onSuccess = { answer -> "Offline model answered: " + answer },
                                    onFailure = { error -> "Offline test failed: " + (error.message ?: "Unknown error") }
                                )
                            } catch (error: Throwable) {
                                testResult = "Offline test failed: " + (error.message ?: "Unknown error")
                            } finally {
                                testing = false
                            }
                        }
                    }
                ) {
                    Text(if (testing) "Testing offline vision..." else "Test Offline Vision")
                }
                if (testResult.isNotBlank()) {
                    Text(testResult, style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    "Test uses a generated blue circle and red rectangle. No internet or camera is required.",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            if (progress.isNotBlank()) {
                Text(progress, style = MaterialTheme.typography.bodySmall)
            }
            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodySmall)
            }

            Text(
                "Offline vision AI was tested on this phone. Use the home-screen manual question " +
                    "section to test Ask Offline with ESP32. Automatic navigation is still in development.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
