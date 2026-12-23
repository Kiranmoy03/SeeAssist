package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.navigation.NavigationModelStore
import com.example.service.NavigationService
import com.example.viewmodel.SeeAssistViewModel
import kotlinx.coroutines.launch

/**
 * Navigation UI is just a controller for NavigationService. The foreground
 * service, not this Compose screen, owns ESP32 frame capture and LiteRT/YOLO.
 * Back/Home/lock screen must not cancel monitoring; use Stop Navigation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NavigationScreen(
    viewModel: SeeAssistViewModel,
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelStore = remember(context) { NavigationModelStore(context.applicationContext) }
    val state by NavigationService.uiState.collectAsState()

    var modelInstalled by remember { mutableStateOf(modelStore.isInstalled()) }
    var importing by remember { mutableStateOf(false) }
    var importStatus by remember { mutableStateOf("") }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && !state.active && !importing) {
            importing = true
            importStatus = "Copying YOLO model into private phone storage..."
            scope.launch {
                try {
                    modelStore.importModel(uri)
                    modelInstalled = modelStore.isInstalled()
                    importStatus = if (modelInstalled) {
                        "YOLO model imported. Connect to SeeAssist_Camera and press Start."
                    } else {
                        "The imported model did not pass verification."
                    }
                } catch (error: Exception) {
                    importStatus = "Import failed: ${error.localizedMessage}"
                } finally {
                    importing = false
                }
            }
        }
    }

    // Returning home leaves the user's explicit monitoring session running.
    BackHandler { onNavigateBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Navigation Mode (Experimental)") },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("nav_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Row(modifier = Modifier.padding(14.dp)) {
                    Icon(Icons.Default.Warning, contentDescription = null)
                    Spacer(Modifier.padding(5.dp))
                    Text(
                        "Prototype camera-relative object announcements only. Cannot determine distance or a safe walking path. Test while stationary, never rely on it for mobility.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }

            Text(
                if (modelInstalled) "YOLO26n (320×320): Imported" else "YOLO26n (320×320): Not imported",
                style = MaterialTheme.typography.titleMedium
            )
            OutlinedButton(
                enabled = !state.active && !importing,
                modifier = Modifier.fillMaxWidth().testTag("navigation_model_import"),
                onClick = { importLauncher.launch(arrayOf("*/*")) }
            ) {
                Text(if (importing) "Importing..." else "Import yolo26n.tflite")
            }

            Button(
                enabled = modelInstalled && !importing,
                modifier = Modifier.fillMaxWidth().height(58.dp)
                    .testTag("navigation_start_stop"),
                onClick = {
                    if (state.active) {
                        NavigationService.stop(context)
                    } else {
                        try {
                            NavigationService.start(context, viewModel.esp32Ip.value)
                            importStatus = ""
                        } catch (error: Exception) {
                            importStatus = "Could not start monitoring: ${error.localizedMessage}"
                        }
                    }
                }
            ) {
                Text(if (state.active) "Stop Navigation" else "Start Navigation")
            }

            Text(
                "Start while the screen is unlocked. Afterwards you may lock the display and listen through Bluetooth earbuds. A foreground notification contains Stop Navigation. Prototype sessions stop automatically after 20 minutes.",
                style = MaterialTheme.typography.bodySmall
            )
            if (importStatus.isNotBlank()) Text(importStatus)
            Text(state.status, style = MaterialTheme.typography.bodyMedium)
            state.inferenceMillis?.let { elapsed ->
                Text("Last YOLO inference: ${elapsed} ms (camera transfer not included)")
            }
            Text("Detected objects (camera-relative positions):", style = MaterialTheme.typography.titleSmall)
            Text(state.observations)

            if (state.lastAnnouncement.isNotBlank()) {
                Text("Latest spoken alert:", style = MaterialTheme.typography.titleSmall)
                Text(state.lastAnnouncement)
            }

            // Preview is informative only. Monitoring continues without a visible UI.
            state.preview?.let { bitmap ->
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Latest ESP32-CAM preview during supervised testing",
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Text(
                "LEFT, CENTRE and RIGHT refer to image position, not safe movement directions. Keep the device stationary while testing.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
