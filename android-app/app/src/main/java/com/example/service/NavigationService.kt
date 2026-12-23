package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.audio.TextToSpeechManager
import com.example.camera.Esp32CameraClient
import com.example.navigation.NavigationAlertPolicy
import com.example.navigation.NavigationModelStore
import com.example.navigation.YoloLiteRtDetector
import com.example.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * User-started foreground ESP32-CAM + YOLO26n monitoring.
 *
 * The foreground service outlives the Compose screen and can keep running with
 * the display locked. It announces camera-relative objects, NOT safe routes.
 * A bounded prototype session prevents runaway wake locks/battery drain.
 */
data class NavigationUiState(
    val active: Boolean = false,
    val status: String = "Navigation monitoring stopped.",
    val observations: String = "No observations yet.",
    val lastAnnouncement: String = "",
    val inferenceMillis: Long? = null,
    val preview: Bitmap? = null
)

class NavigationService : Service() {
    companion object {
        private const val TAG = "SeeAssistNavigation"
        private const val CHANNEL = "seeassist_navigation_monitor"
        private const val NOTIFICATION_ID = 6302
        private const val ACTION_START = "com.example.navigation.START"
        private const val ACTION_STOP = "com.example.navigation.STOP"
        private const val EXTRA_CAMERA_IP = "camera_ip"
        private const val MAX_SESSION_MS = 20L * 60L * 1000L

        private val _uiState = MutableStateFlow(NavigationUiState())
        val uiState: StateFlow<NavigationUiState> = _uiState.asStateFlow()

        /** Must be invoked while the activity is visible (Android FGS policy). */
        fun start(context: Context, ip: String) {
            val intent = Intent(context, NavigationService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CAMERA_IP, ip)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, NavigationService::class.java).apply {
                action = ACTION_STOP
            })
        }
    }

    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(serviceJob + Dispatchers.Default)
    private var monitoringJob: Job? = null
    private var speech: TextToSpeechManager? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var ending = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL, "SeeAssist Navigation", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Camera-based object observations while your phone is locked."
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMonitoring("Navigation monitoring stopped.")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (monitoringJob?.isActive == true) return START_NOT_STICKY
                ending = false
                try {
                    val notice = buildNotification()
                    if (Build.VERSION.SDK_INT >= 34) {
                        startForeground(
                            NOTIFICATION_ID, notice,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notice)
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Foreground start failed", error)
                    _uiState.value = NavigationUiState(status = "Cannot start navigation: ${error.message}")
                    stopSelf()
                    return START_NOT_STICKY
                }
                val ip = intent.getStringExtra(EXTRA_CAMERA_IP).orEmpty()
                _uiState.value = NavigationUiState(active = true, status = "Starting screen-off monitoring...")
                acquireLocks()
                speech = TextToSpeechManager(applicationContext)
                monitoringJob = scope.launch { monitor(ip) }
                return START_NOT_STICKY
            }
            else -> {
                // Never auto-resume microphone/camera monitoring after process death.
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun acquireLocks() {
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            cpuLock = power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "SeeAssist:NavigationCPU"
            ).apply {
                setReferenceCounted(false)
                acquire(MAX_SESSION_MS + 30_000L)
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not keep CPU awake with screen locked", error)
        }
        try {
            val manager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = manager.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SeeAssist:NavigationWiFi"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not keep local Wi-Fi active with screen locked", error)
        }
    }

    private suspend fun monitor(requestedIp: String) {
        val store = NavigationModelStore(applicationContext)
        if (!store.isInstalled()) {
            finishWith("YOLO model is not installed. Import yolo26n.tflite in Navigation.")
            return
        }

        val ip = requestedIp.ifBlank {
            SettingsRepository(applicationContext).esp32IpFlow.first()
        }
        val camera = Esp32CameraClient()
        val policy = NavigationAlertPolicy(
            minConfidence = 0.50f, confirmationFrames = 2, cooldownMillis = 8_000L
        )
        var detector: YoloLiteRtDetector? = null
        val deadline = SystemClock.elapsedRealtime() + MAX_SESSION_MS
        try {
            // Create, run and close the LiteRT interpreter on the SAME background dispatcher.
            // 4-thread inference itself is internally threaded by TensorFlow Lite.
            detector = YoloLiteRtDetector(store.modelFile)
            _uiState.value = _uiState.value.copy(
                status = "Monitoring ESP32 camera. Screen may be locked; stop from notification."
            )

            while (scope.isActive && !ending && SystemClock.elapsedRealtime() < deadline) {
                val image = camera.captureSingleFrameWithRetry(ip)
                if (image.isFailure) {
                    _uiState.value = _uiState.value.copy(
                        status = "Camera error. Reconnecting: ${image.exceptionOrNull()?.localizedMessage}"
                    )
                    delay(900)
                    continue
                }

                val output = detector.detect(image.getOrThrow())
                val detections = output.detections
                val observations = if (detections.isEmpty()) {
                    "No supported objects confidently detected (not a safety assessment)."
                } else {
                    detections.take(6).joinToString("\n") { objectInfo ->
                        val x = (objectInfo.left + objectInfo.right) / 2f
                        val side = when {
                            x < 0.35f -> "left"
                            x > 0.65f -> "right"
                            else -> "centre"
                        }
                        "${objectInfo.label} – $side (${String.format(Locale.US, "%.0f", objectInfo.confidence * 100)}%)"
                    }
                }

                // All state is bounded to one latest preview; no image history.
                _uiState.value = _uiState.value.copy(
                    active = true,
                    status = "Monitoring ESP32 camera (screen-off enabled).",
                    observations = observations,
                    inferenceMillis = output.inferenceMillis,
                    preview = output.preview
                )

                val alerts = policy.evaluateAll(detections, SystemClock.elapsedRealtime())
                val tts = speech
                if (alerts.isNotEmpty() && tts != null && !tts.isSpeaking.value) {
                    val message = alerts.take(3).joinToString(" ")
                    _uiState.value = _uiState.value.copy(lastAnnouncement = message)
                    tts.speak(message)
                }
                delay(300)
            }

            if (!ending && SystemClock.elapsedRealtime() >= deadline) {
                finishWith("20-minute prototype session ended. Restart Navigation to monitor again.")
            }
        } catch (_: CancellationException) {
            // Explicit stop; resources are released in finally.
        } catch (error: Exception) {
            Log.e(TAG, "Background object monitoring failed", error)
            finishWith("Navigation error: ${error.localizedMessage ?: "Unknown error"}")
        } finally {
            withContext(NonCancellable + Dispatchers.Default) {
                detector?.close()
            }
        }
    }

    private fun finishWith(message: String) {
        _uiState.value = _uiState.value.copy(active = false, status = message, preview = null)
        stopSelf()
    }

    private fun stopMonitoring(message: String) {
        ending = true
        monitoringJob?.cancel()
        monitoringJob = null
        _uiState.value = _uiState.value.copy(active = false, status = message, preview = null)
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val launch = PendingIntent.getActivity(
            this, 6302, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 6303, Intent(this, NavigationService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("SeeAssist navigation active")
            .setContentText("YOLO object alerts. Camera view is not a safe route.")
            .setContentIntent(launch)
            .addAction(android.R.drawable.ic_media_pause, "Stop Navigation", stop)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        ending = true
        monitoringJob?.cancel()
        scope.cancel()
        try {
            if (cpuLock?.isHeld == true) cpuLock?.release()
        } catch (error: Exception) { Log.w(TAG, "CPU wake lock release", error) }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (error: Exception) { Log.w(TAG, "Wi-Fi lock release", error) }
        speech?.shutdown()
        speech = null
        if (_uiState.value.active) {
            _uiState.value = _uiState.value.copy(
                active = false,
                status = "Navigation stopped.",
                preview = null
            )
        }
        super.onDestroy()
    }
}
